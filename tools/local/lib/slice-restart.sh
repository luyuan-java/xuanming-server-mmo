# 单独重启本机切片里一个进程要用的环境、端口与就绪判断，battle-crash-window.sh 与 fault-drill.sh 共用（source，不单独执行）。
# 前提：已经 cd 到仓库根目录，并以 GAME_SQL_BOOT_LIBRARY_ONLY=1 source 过 start-slice.sh。缺环境变量、读不回秘密时以 2 退出。
# 与 start-slice.sh 相同的函数、端口表与缺省值由 game-robot 的 SliceScriptsTest 钉住两边逐字相同。

# ---------------------------------------------------------------- 环境：与 start-slice.sh 同一套（重启出来的进程读这里的环境）

# start-slice.sh 必需的四个（它用 : "${名字:?}" 检查）；这里缺了按「前置不满足」退出 2。robot 也读 GAME_LOGIN_DEV_PASSWORD
for required in GAME_GATE_TOKEN_SECRET GAME_LOGIN_DEV_PASSWORD GAME_NODE_LINK_SECRET GAME_DUBBO_SECRET; do
  if [[ -z "${!required:-}" ]]; then
    echo "需要环境变量 $required（与启动切片时相同的值；在启动切片的同一个 shell 里执行本脚本）" >&2
    exit 2
  fi
done

# 部署命名空间的校验：与 start-slice.sh 的 validate_namespace() 逐字相同（SliceScriptsTest 钉住）
validate_namespace() {
  local ns=$1
  if ! (LC_ALL=C; [[ "$ns" =~ ^[a-z][a-z0-9]{0,27}$ ]]) || [[ "$ns" =~ ^(mysql|sys|public)$ ]]; then
    echo "部署命名空间 GAME_NAMESPACE=\"$ns\" 不合法：必须匹配 [a-z][a-z0-9]{0,27}（小写字母开头，只含小写字母与数字，1–28 个字符），且不是保留字 mysql、sys、public；不设则为 game" >&2
    return 1
  fi
}

# 部署命名空间：重启出来的进程必须与还在跑的进程同一个。不同就是另一套部署——同一套 infra 上另有缺省 game 的部署时，以 game 重启的进程会
# 登记进对方的 scene 目录、占对方的节点号租约、连对方的库（跨租户写入），crash-window 的结论也是假的。start-slice.sh 把切片生效的值写在
# run/game-namespace（stop-slice.sh 全部停完后删掉）：没设 GAME_NAMESPACE 就用它；设了而与它不同就拒绝（点名两个值）；两头都没有说明切片已经停掉、
# 或不是当前的 start-slice.sh 起的，同样拒绝（不回落 game）。最后按与进程同一套规则校验。
resolve_slice_namespace() {
  local recorded=""
  if [[ -f run/game-namespace ]]; then
    recorded=$(cat run/game-namespace)
  fi
  if [[ -z "${GAME_NAMESPACE+x}" ]]; then
    if [[ ! -f run/game-namespace ]]; then
      echo "没有环境变量 GAME_NAMESPACE，也没有 run/game-namespace：切片已用 stop-slice.sh 停掉（停完会删这条记录），或不是当前的 tools/local/start-slice.sh 起的；切片在跑就导出启动它时的 GAME_NAMESPACE 再执行" >&2
      return 1
    fi
    GAME_NAMESPACE=$recorded
  elif [[ -f run/game-namespace && "$GAME_NAMESPACE" != "$recorded" ]]; then
    echo "GAME_NAMESPACE=\"$GAME_NAMESPACE\" 与切片启动时的 \"$recorded\"（run/game-namespace）不同：重启出来的进程会进另一个部署，拒绝；取消这个环境变量（用切片的值），或先用 stop-slice.sh 停掉切片再按新值重起" >&2
    return 1
  fi
  validate_namespace "$GAME_NAMESPACE" || return 1
  export GAME_NAMESPACE
}
resolve_slice_namespace || exit 2

# 下面这些的缺省值与 start-slice.sh 逐个相同；启动切片时显式设过别的值，这里也要设成那个值
export GAME_RUN_MODE="${GAME_RUN_MODE:-dev}"
export GAME_SCENE_MIRROR_IDLE_TIMEOUT="${GAME_SCENE_MIRROR_IDLE_TIMEOUT:-5s}"
export GAME_SCENE_INSTANCE_RECLAIM_GRACE="${GAME_SCENE_INSTANCE_RECLAIM_GRACE:-10s}"
export GAME_SCENE_BATTLE_REAPER_INTERVAL="${GAME_SCENE_BATTLE_REAPER_INTERVAL:-2s}"
export GAME_TRADE_MALL_ENABLED="${GAME_TRADE_MALL_ENABLED:-true}"
export GAME_TRADE_COMMERCE_ENABLED="${GAME_TRADE_COMMERCE_ENABLED:-true}"
export GAME_GM_OPS_MALLURL="${GAME_GM_OPS_MALLURL:-http://127.0.0.1:18120}"
# 对局结果 topic 的代次（game-battle 生产、game-match 消费）：重启出来的 game-battle 必须与还在跑的 game-match 用同一个代次
export GAME_BATTLE_RESULT_TOPIC_GENERATION="${GAME_BATTLE_RESULT_TOPIC_GENERATION:-1}"
export GAME_DATA_OPS_ENABLED="${GAME_DATA_OPS_ENABLED:-true}"
export GAME_DATA_OPS_MIN_TARGET_AGE="${GAME_DATA_OPS_MIN_TARGET_AGE:-5s}"
export GAME_DATA_ROLLBACK_SETTLE="${GAME_DATA_ROLLBACK_SETTLE:-3s}"
export GAME_DATA_RECALL_INGEST_SLACK="${GAME_DATA_RECALL_INGEST_SLACK:-5s}"
export GAME_DATA_ROLLBACK_RECHECK_DELAY="${GAME_DATA_ROLLBACK_RECHECK_DELAY:-2s}"
export GAME_GATEWAY_QUEUE_ENABLED="${GAME_GATEWAY_QUEUE_ENABLED:-true}"
export GAME_GATEWAY_RATE_LIMIT_ENABLED="${GAME_GATEWAY_RATE_LIMIT_ENABLED:-true}"
export GAME_MATCH_MAIL_ENABLED="${GAME_MATCH_MAIL_ENABLED:-true}"
GAME_SCENE_MANAGER_URL="${GAME_SCENE_MANAGER_URL:-tri://127.0.0.1:20882}"

if [[ "$GAME_RUN_MODE" != "dev" && "$GAME_RUN_MODE" != "test" ]]; then
  echo "GAME_RUN_MODE=$GAME_RUN_MODE：故障变体要 dev / test 运行模式（dev gather 与 GM 指令在 prod 下关闭）" >&2
  exit 2
fi

# start-slice.sh 生成的秘密：环境变量优先（与它相同的口径），否则从它写下的文件读回同一个值；两头都没有就不是它起的切片。
# 只判断有没有、读进环境，不打印取值。
load_secret() {
  local name=$1 file=$2
  if [[ -n "${!name:-}" ]]; then
    export "$name"
    return 0
  fi
  if [[ ! -s "$file" ]]; then
    echo "没有环境变量 $name，也没有 $file：切片不是 tools/local/start-slice.sh 起的，或者当时这个值是从环境变量来的（那就在这里导出同一个值）" >&2
    return 1
  fi
  export "$name=$(cat "$file")"
}
load_secret GAME_ADMIN_TOKEN run/game-admin-token || exit 2
load_secret GAME_GM_ADMIN_SECRET run/game-gm-admin-secret || exit 2
load_secret GAME_ASSET_OP_SECRET_GUILD run/game-asset-op-secret-guild || exit 2
load_secret GAME_BATTLE_TOKEN_SECRET run/game-battle-token-secret || exit 2
load_secret GAME_SPECTATE_TOKEN_SECRET run/game-spectate-token-secret || exit 2

# 与 start-slice 的新域秘密清单一致；只读回原值，不能为重启进程重新生成签名密钥。
for secret_name in GAME_ASSET_OP_SECRET_MAIL GAME_ASSET_OP_SECRET_TRADE MAIL_PRODUCER_SECRET_ADMIN MAIL_PRODUCER_SECRET_BATTLE MAIL_PRODUCER_SECRET_MATCH MAIL_PRODUCER_SECRET_RANK RANK_PRODUCER_SECRET_MATCH \
    MMORPG_INTERNAL_SECRET_SCENE GAME_MALL_GATEWAY_SECRET GAME_MALL_PAYMENT_SECRET GAME_MALL_DELIVERY_SECRET GAME_MALL_ADMIN_SECRET; do
  load_secret "$secret_name" "run/${secret_name,,}" || exit 2
done

# ---------------------------------------------------------------- 与 start-slice.sh 逐字相同的部分（端口表、启动与就绪判断）

# game-battle 的端口（与 game-battle application.yaml 的缺省一致）：Dubbo 控制面、客户端直连面、管理端口（actuator 与 dev 接口 /admin/battle/dev/*）
BATTLE_RPC_PORT=21200
BATTLE_CLIENT_PORT=12000
BATTLE_MGMT_PORT=18112
MATCH_RPC_PORT=20888

# 场景节点实例：实例名（日志 / PID 文件名） 节点链路 link-port  资产通道 asset-rpc-port  管理端口 server.port
# 资产通道是 Dubbo Triple（game.scene.asset-rpc-port，同 GAME_SCENE_ASSET_RPC_PORT；game-guild 按节点目录直连）；管理端口同 SERVER_PORT（actuator 指标、GM 停机）。
# 同机多实例三个端口都必须各不相同（game-scene application.yaml 的约定）；端口用命令行参数传入，优先级高于配置文件与环境变量。
SCENE_NODES=(
  "game-scene   21000 21100 18104"
  "game-scene-2 21001 21101 18114"
  "game-scene-3 21002 21102 18124"
)

# 起一个进程：$1 实例名（日志 run/logs/<实例名>.log、PID run/pids/<实例名>.pid），$2 模块名（找可执行 jar），其余原样作为进程的命令行参数
launch() {
  local instance=$1 module=$2 jar
  shift 2
  (sql_boot_environment "$instance" "$module")
  jar=$(ls "$module"/target/"$module"-*.jar 2>/dev/null | grep -v -- '-plain' | head -1 || true)
  if [[ -z "$jar" ]]; then
    echo "找不到 $module 的可执行 jar，先 ./mvnw -DskipTests install" >&2
    exit 1
  fi
  echo "启动 $instance ($jar)"
  archive_previous_log "run/logs/$instance.log"
  (sql_boot_environment "$instance" "$module" && exec java -jar "$jar" "$@") > "run/logs/$instance.log" 2>&1 &
  echo $! > "run/pids/$instance.pid"
}

wait_port() {
  local port=$1 name=$2 deadline=$((SECONDS + 90))
  until (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; do
    if ! kill -0 "$(cat "run/pids/$name.pid")" 2>/dev/null; then
      echo "[$name] 进程已退出，看 run/logs/$name.log" >&2
      return 1
    fi
    if (( SECONDS > deadline )); then
      echo "[$name] 90s 内端口 $port 未就绪" >&2
      return 1
    fi
    sleep 1
  done
}

# 主世界频道就绪（批次 5.1，scene-channels-spec §5.2）：scene 节点启动时只建计划里已有的本节点频道，计划还没有本节点（冷 Redis、
# 重启时旧记录已被领导者按死节点删掉）就不带频道起来，等 scene-manager 领导者下一拍（≤ 5 s）铺上、节点下一次拉取（≤ 1 s）建出、
# 立即补发目录后才分得到。端口就绪不代表能进游戏：等管理端口上的 game_scene_channels{state="active"} ≥ 1 再起 gate / gateway。
# 每个 scene 实例各等各的（$2 是该实例的管理端口）：第二个节点的频道由领导者按 per-node 覆盖在它加入后的下一拍铺上。
wait_world_channels() {
  local name=$1 port=$2 deadline=$((SECONDS + 60)) active
  until active=$(curl -fsS "http://127.0.0.1:$port/actuator/prometheus" 2>/dev/null \
      | grep -E '^game_scene_channels\{.*state="active"' | awk '{print int($NF)}' | head -1) && [[ "${active:-0}" -ge 1 ]]; do
    if ! kill -0 "$(cat "run/pids/$name.pid")" 2>/dev/null; then
      echo "[$name] 进程已退出，看 run/logs/$name.log" >&2
      return 1
    fi
    if (( SECONDS > deadline )); then
      echo "[$name] 60s 内没有铺好主世界频道（看 run/logs/game-scene-manager.log 的 world 领导者日志）" >&2
      return 1
    fi
    sleep 1
  done
  # 节点应用计划后立即补发目录；再给一拍余量让 scene-manager 读到
  sleep 1
}

# game-battle 就绪（batch 6.2）：管理端口的 Tomcat 先于节点就绪（/actuator/health 报 UP 比节点就绪早约 2.5 s），不能看 health。
# 节点按「导出 Dubbo（21200）→ 绑直连面（12000）→ 在逻辑线程上开准入闸 → 发布目录 → 打就绪日志」的顺序起来：两个端口都能连之后，
# 再等管理端口上的 game_battle_admission_phase = 1（open），并且日志里出现「节点已就绪」——准入闸打开之后节点还要同步发布一次目录才置
# running，在那之前 dev 管理接口一律回 503（robot battle / battle-edge 靠它建房），只看准入闸会偶发早到（评审意见）。
wait_battle_ready() {
  local name=game-battle deadline=$((SECONDS + 60)) phase
  wait_port "$BATTLE_RPC_PORT" "$name"
  wait_port "$BATTLE_CLIENT_PORT" "$name"
  until phase=$(curl -fsS "http://127.0.0.1:$BATTLE_MGMT_PORT/actuator/prometheus" 2>/dev/null \
      | grep -E '^game_battle_admission_phase(\{| )' | awk '{print int($NF)}' | head -1) && [[ "${phase:-0}" -eq 1 ]] \
      && grep -q "节点已就绪" "run/logs/$name.log" 2>/dev/null; do
    if ! kill -0 "$(cat "run/pids/$name.pid")" 2>/dev/null; then
      echo "[$name] 进程已退出，看 run/logs/$name.log" >&2
      return 1
    fi
    if (( SECONDS > deadline )); then
      echo "[$name] 60s 内准入闸没有打开（game_battle_admission_phase=${phase:-?}，看 run/logs/$name.log 的「节点已就绪」）" >&2
      return 1
    fi
    sleep 1
  done
}

# game-match 就绪（批次 6.4，match-spec §9.8）：进程按「密钥 / 配置表 / 预算检查 → 占发号租约 → 核对评分表结构 → 导出 Dubbo（20888）→ 起凑单 →
# 起评分消费 → 打就绪日志」的顺序起来，任何一步失败即退出。只等端口不够：端口在导出 Dubbo 那一步就开了，而凑单或评分消费起不来时
# 进程随即关闭上下文退出——只看端口会把一个正在退出的进程报成就绪。所以端口能连之后再等日志里出现「match 已就绪」
# （game-match 的 MatchLifecycle 在凑单、观战清扫与评分消费都起来之后打这一行；改那行日志的措辞要同步这里）。
# 不等的两样：Kafka（不可达时评分消费后台每 30 s 重试，不拦启动）；game-battle（它排在后面，就绪之前凑单暂停、队列原样保留）。
wait_match_ready() {
  local name=game-match deadline
  wait_port "$MATCH_RPC_PORT" "$name"
  deadline=$((SECONDS + 60))
  until grep -q "match 已就绪" "run/logs/$name.log" 2>/dev/null; do
    if ! kill -0 "$(cat "run/pids/$name.pid")" 2>/dev/null; then
      echo "[$name] 进程已退出，看 run/logs/$name.log" >&2
      return 1
    fi
    if (( SECONDS > deadline )); then
      echo "[$name] 端口 $MATCH_RPC_PORT 已开，但 60s 内日志里没有出现「match 已就绪」（凑单 / 观战清扫 / 评分消费没起来？看 run/logs/$name.log）" >&2
      return 1
    fi
    sleep 1
  done
}

# 重启一个场景节点（$1 是它在 SCENE_NODES 里的行号，缺省第一个）：命令行与 start-slice.sh 的 start_scene_nodes 相同，等链路 / 资产通道端口与主世界频道就绪
restart_scene_node() {
  local instance link rpc mgmt
  read -r instance link rpc mgmt <<<"${SCENE_NODES[${1:-0}]}"
  launch "$instance" game-scene --server.port="$mgmt" --game.scene.link-port="$link" \
      --game.scene.asset-rpc-port="$rpc" --game.scene.scene-manager-url="$GAME_SCENE_MANAGER_URL"
  wait_port "$link" "$instance"
  wait_port "$rpc" "$instance"
  wait_world_channels "$instance" "$mgmt"
  echo "  $instance 就绪（链路 $link、资产通道 $rpc、管理端口 $mgmt）"
}

# 重启 game-battle：与 start-slice.sh 的主循环相同
restart_battle() {
  launch game-battle game-battle
  wait_battle_ready
  echo "  game-battle 就绪（控制面 $BATTLE_RPC_PORT、直连面 $BATTLE_CLIENT_PORT、管理端口 $BATTLE_MGMT_PORT，准入闸已开）"
}

# ---------------------------------------------------------------- 杀进程与核对

port_open() {
  (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null
}

# kill -9 之后确认目标进程真的没了：进程号不在，而且它的端口一个都连不上（$1 实例名，$2 进程号，$3 Windows 进程号或空串，其余是端口）。
# 20 s 内没死透就失败（Windows 上探一个已关闭的本机端口要 2 s 左右，三个端口探一遍就是 6 s）。
confirm_dead() {
  local name=$1 pid=$2 winpid=$3 deadline port still
  shift 3
  deadline=$((SECONDS + 20))
  while true; do
    still=""
    if kill -0 "$pid" 2>/dev/null; then
      still="进程号 $pid 还在"
    else
      for port in "$@"; do
        if port_open "$port"; then
          still="端口 $port 还连得上"
          break
        fi
      done
    fi
    if [[ -z "$still" ]]; then
      return 0
    fi
    if [[ -n "$winpid" ]] && command -v taskkill >/dev/null 2>&1; then
      # Git Bash：MSYS 的包装进程死了，原生进程还在 → 按 Windows 进程号再杀一次（只试一次）
      taskkill //F //PID "$winpid" >/dev/null 2>&1 || true
      winpid=""
    fi
    if (( SECONDS > deadline )); then
      echo "[$name] kill -9 之后 20s 仍没有死透：$still" >&2
      return 1
    fi
    sleep 0.2
  done
}

# 实例 $1 的启动授权是不是已经用过：写库的进程每次启动都要一份没用过的，旧的那份由服务自己拒绝——杀掉之后才发现就补不起来了。
# 用过的标记是服务写进消费目录的 grant-*.consumed，第一行是授权原件的 SHA-256；不写库的实例没有授权，恒为「没用过」。
boot_grant_used() {
  local file="${MMORPG_SQL_BOOT_CATALOG_DIR:-}/$1.env" sha dir
  sha=$(sed -n 's/^MMORPG_SQL_WRITER_GRANT_SHA256=//p' "$file" 2>/dev/null)
  dir=$(sed -n 's/^MMORPG_SQL_WRITER_CONSUME_DIR=//p' "$file" 2>/dev/null)
  [[ -n "$sha" ]] && grep -qxF "$sha" "$dir"/grant-*.consumed 2>/dev/null
}
