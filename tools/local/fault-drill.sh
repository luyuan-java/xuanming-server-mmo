#!/usr/bin/env bash
# 故障演练：在本机切片上强杀（或正常停）一个服务、再补起，看玩家能不能接着玩。
#   tools/local/fault-drill.sh scene-restart       强杀玩家所在的场景节点：gate 断开留在线上的连接，玩家随后第一次进场就成功
#   tools/local/fault-drill.sh gate-orphan-lease   强杀 gate：场景服还替玩家保留着实体，玩家经补起的 gate 第一次进场就成功
#   tools/local/fault-drill.sh battle-crash [--points before,during,after] [--match-restart no|yes|both]
#                                                  建房前 / 中 / 后让战斗服崩溃（缺省六格：各再做一次同时重启 match）：这一局提前作废，玩家重新开出一局打完
#   tools/local/fault-drill.sh node-loss           强杀一个场景节点、先不补起：上面的人被断开，重登落到还在的节点的同一张图，别的节点不受影响
#   tools/local/fault-drill.sh evacuate-shutdown   正常停一个场景节点：停之前先把人送到别的节点，不断线
# 退出码：0 通过；1 不符合期望，或环境没备好、中途失败；2 没走到要演练的那条路径，不算通过。
# 最后一行是 FAULT_DRILL_PASS|FAIL|INCONCLUSIVE（battle-crash 每格另有一行 FAULT_DRILL_CELL_…），现场在 run/fault-drill/<演练>-<时刻>/。
#
# 前三项对应 mmorpg tools/scripts/fault_drill_*.ps1，步骤的理由与否决的做法见那边 docs/design/smoke-only-defect-gates.md 第 7 节 C。客户端那一侧直接用它的
# Go 机器人（robot/ 的 mode: fault-drill），这里只管杀进程、补起、读 Java 服务的日志下结论。与 mmorpg 不同的地方：
#   - 归属是库里 30 秒的租约，没有再入屏障与会话清理器：被杀场景服的租约没到期时，login 先受理、由 gate 隔一两秒替玩家重发，玩家只点一次。
#   - gate 一死场景服当场知道，玩家进 25 秒的断线保留；重登时 login 请场景服让出。所以 gate 那一项卡的是这 25 秒，不是两分钟后的清扫。
#   - match 不记「开战成功」，开过哪些局看机器人的阶段文件；「建房中」那一局的客户端可能已经收到开局通知，不据此判失败。
# 后两项用本仓的 Java 机器人（game-robot 的 node-loss / evacuate-shutdown 子命令，docs/porting/scene-drain-spec.md §11.4 的 K1、K10），判定都在机器人里：
# Go 机器人不认连接被关，也不看节点。
#
# 前置：
#   1. 切片已用 tools/local/start-slice.sh 起好（dev / test 运行模式），在启动它的同一个 shell 里执行（要的环境变量同 battle-crash-window.sh）。
#      scene-restart 用 GAME_SCENE_NODES=2 起：只有一个场景节点时要等它重启好才能进场，慢过 30 秒的租约就走不到「替玩家等」（退出 2）。
#      node-loss、evacuate-shutdown 至少要两个场景节点。
#   2. 写库的进程（game-scene、game-match）每次启动都要一份没用过的启动授权：先换好 $MMORPG_SQL_BOOT_CATALOG_DIR/<实例名>.env，或者设
#      GAME_SQL_BOOT_ISSUE=<命令>，由本脚本在每次强杀前以实例名为参数调一次。用过的授权在动手之前就报出来；本脚本不签发、不绕过。
#   3. 前三项：有 Go，C++/Go 仓在同级目录 ../xuanming-server-mmo-cpp（在别处用 GAME_GO_REPO 指）。只编译它、读它的配置表，不往里写。
#      后两项：game-robot 的可执行 jar 是新打的。
# 不清理角色：前三项各用固定账号（robot_9961、robot_9962、robot_9963–9968），重跑还是同一批；后两项每次三个新号。
set -euo pipefail
cd "$(dirname "$0")/../.."
GAME_SQL_BOOT_LIBRARY_ONLY=1 source tools/local/start-slice.sh
source tools/local/lib/fault-drill-verdicts.sh

usage() {
  sed -n '2,10p' "$0" | sed -e 's/^# \{0,1\}//'
}

SCENARIO=""
POINTS=before,during,after
MATCH_RESTART=both
while (( $# > 0 )); do
  case "$1" in
    scene-restart|gate-orphan-lease|battle-crash|node-loss|evacuate-shutdown) SCENARIO=$1 ;;
    --points=*) POINTS=${1#*=} ;;
    --match-restart=*) MATCH_RESTART=${1#*=} ;;
    --points|--match-restart)
      (( $# > 1 )) || { echo "$1 缺少取值" >&2; exit 1; }
      if [[ "$1" == --points ]]; then POINTS=$2; else MATCH_RESTART=$2; fi
      shift
      ;;
    -h|--help) usage; exit 0 ;;
    *) echo "不认识的参数：$1" >&2; usage >&2; exit 1 ;;
  esac
  shift
done
if [[ -z "$SCENARIO" || ! "$POINTS" =~ ^(before|during|after)(,(before|during|after))*$ || ! "$MATCH_RESTART" =~ ^(no|yes|both)$ ]]; then
  usage >&2
  exit 1
fi

# 重启要用的环境、端口与就绪判断。它缺东西时以 2 退出；这里 2 另有含义，改成 1
trap 'exit 1' EXIT
source tools/local/lib/slice-restart.sh
trap - EXIT

OUT="run/fault-drill/$SCENARIO-$LOG_ARCHIVE_STAMP"
GO_ROBOT_DIR="${GAME_GO_REPO:-../xuanming-server-mmo-cpp}/robot"
ROBOT_EXE="run/fault-drill/robot.exe"
RESULT_PREFIX=FAULT_DRILL
FACTS=()
REPORTED=0
ARMED=0                 # 在跑的战斗服开着故障点
declare -A DOWN=()      # 本脚本杀掉、还没补起的实例名
declare -A LEG_PID=()   # 机器人腿的标签 → 进程号
declare -A LOG_FROM=()  # 实例名 → 它的日志从第几个字节之后算这次演练的

say() { echo "[fault-drill] $*"; }

# 打印结果行并按结论退出。battle-crash 的一格跑在子 shell 里，结束的是那一格
finish() {
  REPORTED=1
  result_line "$RESULT_PREFIX" "scenario=$SCENARIO" ${FACTS[@]+"${FACTS[@]}"} | tee -a "$OUT/result.txt"
  case "$(verdict_outcome)" in PASS) exit 0 ;; INCONCLUSIVE) exit 2 ;; *) exit 1 ;; esac
}

die() {
  FAILURES+=("drill aborted: $1")
  finish
}

# 收尾：结束还在跑的机器人、删掉带口令的配置；中途失败时把杀掉的服补回来，开着故障点的战斗服换回不带故障点的
on_exit() {
  local status=$? pid name
  trap - EXIT
  unset GAME_BATTLE_FAULT_POINT
  if (( REPORTED == 0 )); then
    status=1
    FAILURES+=("drill aborted: a step failed, see the messages above")
    result_line "$RESULT_PREFIX" "scenario=$SCENARIO" ${FACTS[@]+"${FACTS[@]}"} | tee -a "$OUT/result.txt"
  fi
  for pid in ${LEG_PID[@]+"${LEG_PID[@]}"}; do kill "$pid" 2>/dev/null || true; done
  rm -f -- "${OUT:?}"/*/robot.yaml
  if (( ARMED != 0 )) && slice_process_alive game-battle; then
    kill_service game-battle || true
  fi
  for name in "${!DOWN[@]}"; do
    ! slice_process_alive "$name" || continue
    say "restarting $name after the aborted drill"
    # 放到后台再等：写成「revive || …」的话里面的失败不会停下来
    revive "$name" &
    wait $! || echo "补不起 $name：先 stop-slice.sh 再 start-slice.sh 重起切片" >&2
  done
  exit "$status"
}

# 每隔半秒看一次条件（$2 起是命令），$1 秒内成立返回 0
wait_until() {
  local deadline=$((SECONDS + $1))
  shift
  until "$@"; do
    (( SECONDS < deadline )) || return 1
    sleep 0.5
  done
}

mark_log() { LOG_FROM[$1]=$(wc -c < "run/logs/$1.log"); }
log_since() { tail -c "+$((${LOG_FROM[$1]:-0} + 1))" "run/logs/$1.log"; }

# ---------------------------------------------------------------- 服务：强杀与补起

# 实例 $1 的端口（强杀之后逐个确认连不上）
service_ports() {
  local node name link rpc mgmt
  case "$1" in
    game-battle) echo "$BATTLE_RPC_PORT $BATTLE_CLIENT_PORT $BATTLE_MGMT_PORT" ;;
    game-match) echo "$MATCH_RPC_PORT" ;;
    game-gate) echo 11000 ;;
    *) for node in "${SCENE_NODES[@]}"; do
         read -r name link rpc mgmt <<< "$node"
         [[ "$name" != "$1" ]] || echo "$link $rpc $mgmt"
       done ;;
  esac
}

# 写库的实例在强杀之前先确认补得起来：授权用过了就请 GAME_SQL_BOOT_ISSUE 换一份
ensure_unused_boot() {
  boot_grant_used "$1" || return 0
  if [[ -n "${GAME_SQL_BOOT_ISSUE:-}" ]]; then
    "$GAME_SQL_BOOT_ISSUE" "$1" || die "GAME_SQL_BOOT_ISSUE failed for $1"
  fi
  ! boot_grant_used "$1" || die "the boot grant of $1 has been used, it could not be restarted after the kill: put an unused one into \$MMORPG_SQL_BOOT_CATALOG_DIR/$1.env or set GAME_SQL_BOOT_ISSUE"
}

# 强杀实例 $1 并确认死透
kill_service() {
  local name=$1 pid winpid=""
  slice_process_alive "$name" || die "$name is not running"
  pid=$(cat "run/pids/$name.pid")
  [[ ! -r "/proc/$pid/winpid" ]] || winpid=$(cat "/proc/$pid/winpid")
  DOWN[$name]=1
  kill -9 "$pid" 2>/dev/null || true
  # shellcheck disable=SC2046
  confirm_dead "$name" "$pid" "$winpid" $(service_ports "$name")
  say "killed $name (pid $pid)"
}

# 按 start-slice.sh 的同一条命令行补起实例 $1 并等到就绪
revive() {
  local row name
  case "$1" in
    game-battle) restart_battle ;;
    game-match) launch game-match game-match; wait_match_ready ;;
    game-gate) launch game-gate game-gate; wait_port 11000 game-gate ;;
    *) for row in "${!SCENE_NODES[@]}"; do
         read -r name _ <<< "${SCENE_NODES[$row]}"
         [[ "$name" != "$1" ]] || restart_scene_node "$row"
       done ;;
  esac
  unset "DOWN[$1]"
  LOG_FROM[$1]=0   # launch 把上一轮的日志归档了，新日志从头算
}

alive_scene_nodes() {
  local node name
  for node in "${SCENE_NODES[@]}"; do
    read -r name _ <<< "$node"
    ! slice_process_alive "$name" || echo "$name"
  done
}

# 玩家 $1 从 mark_log 起在哪个场景节点进的场（结果放进 HOME_NODE）
find_home_node() {
  local name
  for name in $(alive_scene_nodes); do
    if log_since "$name" | grep -F "$SCENE_LOG_ENTERED$1 " > /dev/null; then
      HOME_NODE=$name
      return 0
    fi
  done
  return 1
}

# ---------------------------------------------------------------- 机器人

native_path() { if command -v cygpath > /dev/null; then cygpath -am "$1"; else (cd "$1" && pwd); fi; }

# 起一条机器人腿：$1 标签，$2 腿，$3 账号，$4 时限秒，其余是 fault_drill 下追加的配置行。
# 配置里有开发登录口令：不回显，本脚本退出时删掉这份文件
start_leg() {
  local label=$1 leg=$2 account=$3 deadline=$4 dir="$OUT/$1" password=${GAME_LOGIN_DEV_PASSWORD//\'/\'\'} line
  shift 4
  mkdir -p "$dir"
  {
    printf '%s\n' "gateway_addr: \"http://127.0.0.1:18081\"" "zone_id: 1" "robot_count: 1" "account_fmt: \"robot_%04d\"" "password: '$password'" \
      "skill_ids: []" "table_dir: \"$(native_path "$GO_ROBOT_DIR/../generated/tables")\"" "action_interval: 3" "report_interval: 5" \
      "mode: \"fault-drill\"" "auth_type: \"password\"" "fault_drill:" "  leg: \"$leg\"" "  account: \"$account\"" \
      "  phase_dir: \"$(native_path "$dir")\"" "  deadline_seconds: $deadline"
    for line in "$@"; do echo "  $line"; done
  } > "$dir/robot.yaml"
  "$ROBOT_EXE" -c "$dir/robot.yaml" > "$dir/robot.log" 2>&1 &
  LEG_PID[$label]=$!
}

leg_running() { kill -0 "${LEG_PID[$1]}" 2>/dev/null; }
leg_exited() { ! leg_running "$1"; }
phase_or_exit() { [[ -f "$OUT/$1/$2.json" ]] || leg_exited "$1"; }

# 等腿 $1 写出阶段文件 $2，至多 $3 秒；腿先退出也算失败
wait_phase() {
  wait_until "$3" phase_or_exit "$1" "$2" || die "the robot leg $1 did not reach $2 within $3s"
  [[ -f "$OUT/$1/$2.json" ]] || die "the robot leg $1 exited before $2, see $OUT/$1/robot.log"
}

# 等腿 $1 退出，至多 $2 秒；退出码（或 timeout）放进 LEG_STATUS
wait_leg() {
  LEG_STATUS=0
  if wait_until "$2" leg_exited "$1"; then
    wait "${LEG_PID[$1]}" || LEG_STATUS=$?
  else
    LEG_STATUS=timeout
    kill "${LEG_PID[$1]}" 2>/dev/null || true
  fi
}

# 登录进场并留在线上：$1 账号。玩家号放进 PLAYER，所在场景节点放进 HOME_NODE
hold_player() {
  local name
  for name in $(alive_scene_nodes); do mark_log "$name"; done
  start_leg hold hold "$1" 900
  wait_phase hold hold.ready 90
  PLAYER=$(phase_field "$OUT/hold/hold.ready.json" player_id)
  FACTS+=("player_id=$PLAYER")
  wait_until 5 find_home_node "$PLAYER" || die "no scene node logged the enter of player $PLAYER"
  say "player $PLAYER is online on $HOME_NODE"
}

# 同一账号重登，只发一次 EnterGame。结果在 $OUT/enter/enter.result.json 与 LEG_STATUS，login 日志在 $OUT/login.log
enter_once() {
  mark_log game-login
  start_leg enter enter-once "$1" 60
  wait_leg enter 90
  log_since game-login > "$OUT/login.log"
  FACTS+=("enter_elapsed_ms=$(phase_field "$OUT/enter/enter.result.json" elapsed_ms)")
}

placed_or_exit() { [[ -f "$OUT/placed.json" ]] || leg_exited robot; }
target_exited() { ! slice_process_alive "$TARGET"; }

# 用 Java 机器人跑本次演练同名的子命令（game-robot 的 EvacuationScenario）：它让三个新号落好位，把该停 / 该杀的节点号写进 placed.json，
# 然后等这边动手。节点号放进 NODE_ID，对应的实例名与管理端口放进 TARGET、TARGET_MGMT，并先确认它补得起来
place_players() {
  local node name link rpc mgmt
  TARGET=""
  # shellcheck disable=SC2086
  java ${GAME_ROBOT_JAVA_OPTS:-} -Dstdout.encoding=UTF-8 -jar "$JAVA_ROBOT_JAR" "$SCENARIO" --crash-state "$OUT/placed.json" > "$OUT/robot.log" 2>&1 &
  LEG_PID[robot]=$!
  wait_until 120 placed_or_exit || die "the robot did not place its players within 120s, see $OUT/robot.log"
  [[ -f "$OUT/placed.json" ]] || die "the robot exited before its players were placed, see $OUT/robot.log"
  NODE_ID=$(phase_field "$OUT/placed.json" node_id)
  for node in "${SCENE_NODES[@]}"; do
    read -r name link rpc mgmt <<< "$node"
    curl -fsS "http://127.0.0.1:$mgmt/gm/identity" > "$OUT/identity.json" 2>/dev/null || continue
    if [[ "$(phase_field "$OUT/identity.json" node_id)" == "$NODE_ID" ]]; then
      TARGET=$name
      TARGET_MGMT=$mgmt
    fi
  done
  [[ -n "$TARGET" ]] || die "no scene instance of this slice answers as node $NODE_ID"
  FACTS+=("node_id=$NODE_ID" "instance=$TARGET")
  ensure_unused_boot "$TARGET"
  say "the players are on node $NODE_ID ($TARGET)"
}

# 等 Java 机器人看完，至多 $1 秒；不符合的检查抄进结果行
judge_java_robot() {
  wait_leg robot "$1"
  [[ "$LEG_STATUS" == 0 ]] || FAILURES+=("the robot exited with $LEG_STATUS: $(grep -F '[失败]' "$OUT/robot.log" | head -3 | tr -d '\r' | tr '\n' ' ' || true)")
}

# ---------------------------------------------------------------- 五种演练

scene_restart() {
  local restart=""
  hold_player robot_9961
  ensure_unused_boot "$HOME_NODE"
  mark_log game-gate
  kill_service "$HOME_NODE"
  if [[ -n "$(alive_scene_nodes)" ]]; then
    # 还有别的场景节点：不等被杀的补起，玩家立刻重登，肯定落在租约到期之前
    revive "$HOME_NODE" &
    restart=$!
  else
    revive "$HOME_NODE"
  fi
  enter_once robot_9961
  log_since game-gate > "$OUT/gate.log"
  touch "$OUT/hold/hold.stop"
  if [[ -n "$restart" ]]; then
    wait "$restart"
    DOWN=()   # 补起在子 shell 里做的，这边的账自己销
  fi
  judge_scene_restart "$PLAYER" "$OUT/enter/enter.result.json" "$LEG_STATUS" "$OUT/login.log" "$OUT/gate.log"
}

gate_orphan_lease() {
  local killed
  hold_player robot_9962
  mark_log "$HOME_NODE"
  kill_service game-gate
  killed=$SECONDS
  touch "$OUT/hold/hold.stop"
  revive game-gate
  # 被杀的 gate 在节点目录里最多再挂 15 秒，这段时间网关可能还把它发给客户端，那张票补起的 gate 不认
  while (( SECONDS - killed < 17 )); do sleep 0.2; done
  enter_once robot_9962
  log_since "$HOME_NODE" > "$OUT/scene.log"
  judge_gate_orphan_lease "$PLAYER" "$OUT/enter/enter.result.json" "$LEG_STATUS" "$OUT/login.log" "$OUT/scene.log"
}

# 目录里只剩一个战斗节点（game-match 的管理端口 18113 上看）：上一次被杀的最多再挂 15 秒，它还在时成局可能落到它头上
single_battle_node() {
  [[ "$(curl -fsS http://127.0.0.1:18113/actuator/prometheus 2>/dev/null | awk '/^game_match_battle_nodes\{/ {n += $NF} END {print n + 0}')" == 1 ]]
}
battle_exited() { ! slice_process_alive game-battle; }
# 腿 $1 有没有开出被击中的那一局（$2，可以为空）以外的局
new_battle_started() {
  local file battle
  for file in "$OUT/$1"/battle.started.*.json; do
    battle=$(phase_field "$file" battle_id)
    [[ -z "$battle" || "$battle" == "$2" ]] || return 0
  done
  return 1
}

# battle-crash 的一格：$1 时点，$2 是否同时重启 match（no / yes），$3 账号
battle_cell() {
  local point=$1 with_match=$2 account=$3 label focus="" options=() ready aborted=0 started=0 limit=75 deadline
  trap on_exit EXIT
  RESULT_PREFIX=FAULT_DRILL_CELL
  FACTS=("point=$point" "match_restart=$with_match")
  label="$point-match-$with_match"
  [[ "$with_match" == no ]] || ensure_unused_boot game-match
  wait_until 60 single_battle_node || die "match does not see exactly one battle node before the cell starts"
  if [[ "$point" == during ]]; then
    # 换成开着故障点的战斗服：局建好、应答发出之前它自己退出。等被换下的那个从目录里消失，成局只能落到它头上
    kill_service game-battle
    ARMED=1
    GAME_BATTLE_FAULT_POINT=crash_before_create_battle_reply revive game-battle
    grep -F "${BATTLE_LOG_FAULT_ARMED}crash_before_create_battle_reply" run/logs/game-battle.log > /dev/null \
      || die "the restarted battle node did not arm the fault point: is its jar older than the source?"
    wait_until 60 single_battle_node || die "the replaced battle node is still registered after 60s"
  fi
  mark_log game-match
  # 建房前：先杀再放行排队；建房后：机器人拿到这一局的战斗直连就停手，留给脚本杀
  [[ "$point" != before ]] || options=("wait_go_file: true")
  [[ "$point" != after ]] || options=("hold_first_battle: true")
  start_leg "$label" battle "$account" 600 ${options[@]+"${options[@]}"}
  wait_phase "$label" battle.entered 120
  case "$point" in
    before) kill_service game-battle ;;
    during)
      wait_until 180 battle_exited || die "the battle node did not reach the fault point within 180s"
      ARMED=0
      DOWN[game-battle]=1
      focus=$(sed -nE "s/.*crash_before_create_battle_reply$BATTLE_LOG_FAULT_FIRED([0-9]+);.*/\1/p" run/logs/game-battle.log | head -1)
      [[ -n "$focus" ]] || die "the battle node exited without its fault point line: it crashed somewhere else"
      ;;
    after)
      wait_phase "$label" battle.direct 120
      focus=$(phase_field "$OUT/$label/battle.direct.json" battle_id)
      kill_service game-battle
      ;;
  esac
  FACTS+=("hit_battle_id=${focus:-none}")
  [[ "$with_match" == no ]] || kill_service game-match
  [[ "$point" != before ]] || touch "$OUT/$label/battle.go"
  if [[ "$with_match" == yes ]]; then
    revive game-match
    # 建房到一半 match 也没了：要等这一局 120 秒的工作租约到期才轮到恢复
    [[ "$point" != during ]] || limit=195
  fi
  revive game-battle
  ready=$SECONDS
  say "[$label] restarted servers are ready, hit battle: ${focus:-none}"

  # 作废与重新开局的时刻在这里当场量，日志只用来认是哪一局
  deadline=$((ready + limit + 90))
  while (( started == 0 && SECONDS < deadline )) && leg_running "$label"; do
    log_since game-match > "$OUT/$label/match.log"
    (( aborted != 0 )) || ! aborted_battles "$OUT/$label/match.log" | grep -E "^${focus:-[0-9]+} " > /dev/null || aborted=$SECONDS
    ! new_battle_started "$label" "$focus" || started=$SECONDS
    sleep 0.5
  done
  (( aborted == 0 )) || FACTS+=("abort_after_ready_s=$((aborted - ready))")
  (( started == 0 )) || FACTS+=("start_after_ready_s=$((started - ready))")
  judge_battle_times "$ready" "$aborted" "$started" "$limit"
  wait_leg "$label" 630
  log_since game-match > "$OUT/$label/match.log"
  judge_battle_crash "$point" "$LEG_STATUS" "$OUT/$label" "$focus" "$OUT/$label/match.log"
  finish
}

battle_crash() {
  local point with_match cell account=9963 offset modes=(no yes)
  [[ "$MATCH_RESTART" == both ]] || modes=("$MATCH_RESTART")
  for point in before during after; do
    if [[ ",$POINTS," == *",$point,"* ]]; then
      for with_match in "${modes[@]}"; do
        cell=0
        offset=0
        [[ "$with_match" == no ]] || offset=1
        # 放到后台再等：一格中途失败只结束它自己，由它的 on_exit 把服补回来
        battle_cell "$point" "$with_match" "robot_$((account + offset))" &
        wait $! || cell=$?
        case "$cell" in
          0) ;;
          2) INCONCLUSIVE+=("$point/match_restart=$with_match") ;;
          *) FAILURES+=("$point/match_restart=$with_match") ;;
        esac
      done
    fi
    account=$((account + 2))   # 每个时点两个账号，只跑其中几格时账号也不变
  done
}

# 机器人看完了才补起：人要落到还在的节点上，不是等它回来
node_loss() {
  place_players
  kill_service "$TARGET"
  judge_java_robot 180
  revive "$TARGET"
}

evacuate_shutdown() {
  local pid
  place_players
  pid=$(cat "run/pids/$TARGET.pid")
  DOWN[$TARGET]=1
  if [[ -r "/proc/$pid/winpid" ]]; then
    # Windows 上的 kill 直接结束进程、不走停机流程，改用签名停机
    java tools/GmShutdown.java --url "http://127.0.0.1:$TARGET_MGMT" --operator fault-drill --reason "$SCENARIO" --expect-node "$NODE_ID" \
      > "$OUT/shutdown.log" 2>&1 || die "the signed shutdown of $TARGET was refused, see $OUT/shutdown.log"
  else
    kill "$pid"   # SIGTERM，与 K8s 停 Pod 走同一条路
  fi
  say "asked $TARGET (pid $pid) to stop"
  judge_java_robot 120
  wait_until 60 target_exited || die "$TARGET did not exit within 60s after the stop request"
  revive "$TARGET"
}

# ---------------------------------------------------------------- 主流程

mkdir -p "$OUT"
trap on_exit EXIT
[[ -z "${GAME_BATTLE_FAULT_POINT:-}" ]] || die "GAME_BATTLE_FAULT_POINT is set in this shell: every restarted battle node would crash, unset it first"
for name in game-gateway game-gate game-login game-scene-manager game-scene game-match game-battle game-data; do
  slice_process_alive "$name" || die "$name is not running, start the slice first: tools/local/start-slice.sh"
done
case "$SCENARIO" in
  node-loss|evacuate-shutdown)
    JAVA_ROBOT_JAR=$(ls game-robot/target/game-robot-*.jar 2>/dev/null | grep -v -- '-plain' | head -1 || true)
    [[ -n "$JAVA_ROBOT_JAR" ]] || die "no game-robot jar, run ./mvnw -DskipTests install first"
    ;;
  *)
    [[ -d "$GO_ROBOT_DIR" ]] || die "no Go robot at $GO_ROBOT_DIR: set GAME_GO_REPO to the C++/Go checkout"
    command -v go > /dev/null || die "go is not on PATH"
    exe=$(native_path "$(dirname "$ROBOT_EXE")")/$(basename "$ROBOT_EXE")
    (cd "$GO_ROBOT_DIR" && go build -o "$exe" .) || die "the Go robot did not build"
    ;;
esac

"${SCENARIO//-/_}"
finish
