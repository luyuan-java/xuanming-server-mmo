#!/usr/bin/env bash
# 压测前后对比：抓各进程的 Prometheus 指标，把两次压测排成「改前 / 改后」两列。没有这张表，不要说性能变好了。
#   tools/local/stress-report.sh snap <目录> [实例名=地址 …]     抓一次。一次压测至少抓两次：压力稳定后、结束前；中间多抓几次，「max」几行更准
#   tools/local/stress-report.sh compare <改前目录> <改后目录>   打印对比表
# 不给地址就抓本机切片，没起的跳过；进程在别的机器上时写成 game-gate=http://<主机>:18103/actuator/prometheus。
# 每秒、均值、p99 都是一次压测里最后一次快照减第一次；没有这条序列打印 n/a，不当成 0；没有样本打印 -。
# 退出码：0 正常；1 用法错误，或一个进程都没答；2 快照不够，或中途有进程重启、少抓了一份，这段时间的量算不出来。
# 压力用 mmorpg 仓的 Go 机器人给，怎么起见 game-robot/README.md「压测对比」。
set -euo pipefail
export LC_ALL=C

# 本机切片各进程的管理端口
SLICE="game-gateway:18105 game-login:18101 game-scene-manager:18102 game-gate:18103 game-gate-z2:18123
  game-scene:18104 game-scene-2:18114 game-scene-3:18124 game-scene-z2:18115 game-battle:18112 game-match:18113
  game-data:18106 game-friend:18107 game-chat:18108 game-team:18109 game-guild:18110 game-trade:18111 game-mail:18116
  game-rank:18117 game-inbox:18118 game-content-guard:18119 game-mall:18121 game-payment:18125 game-gm-admin:18129"

# 名字|算法|指标。算法：rate 每秒（/ 后面是除数）；avg、p99 是毫秒，指标写不带 _sum、_bucket 的名字；max 是各次快照里最大的一次
rows() {
  cat <<'EOF'
players online, max|max|game_scene_players
client connections, max|max|gate_connections_current
client requests /s|rate|game_gate_client_requests_total
pushes /s|rate|game_gate_pushes_total
scene to gate frames /s|rate|game_scene_link_frames_total{direction="out"}
logins /s|rate|game_login_requests_seconds_count{method="Login"}
enter game /s|rate|game_login_requests_seconds_count{method="EnterGame"}
enter game avg, ms|avg|game_login_requests_seconds{method="EnterGame"}
enter game p99, ms|p99|game_login_requests_seconds{method="EnterGame"}
owner claim p99, ms|p99|game_login_owner_claims_seconds
scene assign p99, ms|p99|game_scene_manager_assign_seconds
gate to backend avg, ms|avg|game_gate_backend_calls_seconds
gate to backend p99, ms|p99|game_gate_backend_calls_seconds
gate to backend errors /s|rate|game_gate_backend_calls_seconds_count{result="error"}
scene tick avg, ms|avg|game_scene_tick_seconds
scene tick p99, ms|p99|game_scene_tick_seconds
scene logic queue wait p99, ms|p99|game_scene_logic_task_wait_seconds
scene broadcast avg, ms|avg|game_scene_broadcast_seconds
player saves /s|rate|game_scene_storage_writes_seconds_count
player save avg, ms|avg|game_scene_storage_writes_seconds
player save p99, ms|p99|game_scene_storage_writes_seconds
sql connections in use, max|max|game_sql_pool_active
sql connection wait avg, ms|avg|game_sql_pool_wait_seconds
sql rollbacks /s|rate|game_sql_tx_rolled_back_total
battle rooms, max|max|game_battle_rooms
battle round p99, ms|p99|game_battle_round_resolve_seconds
match round p99, ms|p99|game_match_pool_round_seconds
match wait p99, ms|p99|game_match_wait_seconds
gate link frames dropped /s|rate|game_gate_link_dropped_total
scene link frames dropped /s|rate|game_scene_link_dropped_total
gate CPU, cores|rate/1e9|process_cpu_time_ns_total{application="game-gate"}
scene CPU, cores|rate/1e9|process_cpu_time_ns_total{application="game-scene"}
login CPU, cores|rate/1e9|process_cpu_time_ns_total{application="game-login"}
gate GC pause, % of time|rate/0.01|jvm_gc_pause_seconds_sum{application="game-gate"}
scene GC pause, % of time|rate/0.01|jvm_gc_pause_seconds_sum{application="game-scene"}
login GC pause, % of time|rate/0.01|jvm_gc_pause_seconds_sum{application="game-login"}
EOF
}

usage() {
  sed -n '3,4p' "$0" | sed -e 's/^# \{0,1\}//' >&2
  exit 1
}

snap() {
  local dir=$1 at target name body answered=0 missing="" targets=()
  shift
  for target in "$@"; do
    [[ "$target" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*=https?:// ]] || usage
    targets+=("$target")
  done
  if (( $# == 0 )); then
    for target in $SLICE; do
      targets+=("${target%:*}=http://127.0.0.1:${target#*:}/actuator/prometheus")
    done
  fi
  at=$(date +%s)
  mkdir -p "$dir/$at"
  for target in "${targets[@]}"; do
    { body=$(curl -fsS --max-time 10 "${target#*=}" 2>/dev/null) && printf '%s\n' "$body" > "$dir/$at/${target%%=*}.prom"; } &
  done
  wait
  for target in "${targets[@]}"; do
    name=${target%%=*}
    if [[ -s "$dir/$at/$name.prom" ]]; then answered=$((answered + 1)); else missing+=" $name"; fi
  done
  if (( answered == 0 )); then
    rmdir "$dir/$at"
    echo "no process answered on its metrics address" >&2
    exit 1
  fi
  echo "$dir/$at: $answered processes${missing:+, no answer from:$missing}"
}

# 一次压测（目录 $1）的各行数值，一行一个：先是时长与进程数，然后次序同 rows
summarize() {
  local stages
  stages=$(ls "$1" 2>/dev/null | grep -E '^[0-9]+$' | sort -n || true)
  if (( $(grep -c . <<< "$stages" || true) < 2 )); then
    echo "$1: needs at least two snapshots, one after the load has settled and one before it ends" >&2
    return 2
  fi
  awk -F'|' -v dir="$1" -v first="$(head -1 <<< "$stages")" -v last="$(tail -1 <<< "$stages")" '
    function wants(labels, filter,   part, i) {
      for (i = split(filter, part, ","); i > 0; i--) if (!index(labels, "," part[i])) return 0
      return 1
    }
    function upper(le) { return le == "+Inf" ? 1e300 : le + 0 }
    # 同 Prometheus 的 histogram_quantile：在落到的那一格里线性插值；落在最后一格只知道比上一个界大
    function p99(row,   le, n, i, j, swap, rank, below, floor) {
      n = split(bounds[row], le, " ")
      for (i = 2; i <= n; i++)
        for (j = i; j > 1 && upper(le[j - 1]) > upper(le[j]); j--) { swap = le[j]; le[j] = le[j - 1]; le[j - 1] = swap }
      rank = 0.99 * bucket[row, "+Inf"]
      if (rank <= 0) return "-"
      for (i = 1; bucket[row, le[i]] < rank; i++) { below = bucket[row, le[i]]; floor = le[i] }
      if (le[i] == "+Inf") return ">" floor * 1000
      return (floor + (le[i] - floor) * (rank - below) / (bucket[row, le[i]] - below)) * 1000
    }
    FNR == NR {
      rows++
      split($2, how, "/"); kind[rows] = how[1]; divisor[rows] = how[2] ? how[2] : 1
      brace = index($3, "{")
      metric = brace ? substr($3, 1, brace - 1) : $3
      filter[rows] = brace ? substr($3, brace + 1, length($3) - brace - 1) : ""
      if (kind[rows] == "avg") { used[metric "_sum"] = used[metric "_sum"] " " rows; metric = metric "_count" }
      if (kind[rows] == "p99") metric = metric "_bucket"
      used[metric] = used[metric] " " rows
      next
    }
    FNR == 1 { n = split(FILENAME, path, "/"); stage = path[n - 1]; process = path[n]; sub(/\.prom$/, "", process) }
    /^#/ || !match($0, / [^ ]+$/) { next }
    {
      value = substr($0, RSTART + 1) + 0
      brace = index($0, "{")
      metric = substr($0, 1, (brace ? brace : RSTART) - 1)
      if (metric == "process_start_time_seconds") { started[process, stage] = value; processes[process] = 1 }
      if (!(metric in used)) next
      labels = brace ? "," substr($0, brace + 1, RSTART - 2 - brace) : ""
      le = match(labels, /,le="[^"]*"/) ? substr(labels, RSTART + 5, RLENGTH - 6) : ""
      change = stage == last ? value : stage == first ? -value : 0
      for (i = split(used[metric], row, " "); i > 0; i--) {
        r = row[i]
        if (!wants(labels, filter[r])) continue
        seen[r] = 1
        if (kind[r] == "max") gauge[r, stage] += value
        else if (kind[r] == "p99") { if (!((r, le) in bucket)) bounds[r] = bounds[r] " " le; bucket[r, le] += change }
        else if (metric ~ /_sum$/ && kind[r] == "avg") total[r] += change
        else count[r] += change
      }
      stages[stage] = 1
    }
    END {
      for (p in processes) {
        scraped++
        if (started[p, first] != started[p, last]) {
          print dir ": " p " restarted or was not scraped at both ends of the run, its counters cannot be compared" > "/dev/stderr"
          bad = 1
        }
      }
      if (bad) exit 2
      print last - first
      print scraped + 0
      for (r = 1; r <= rows; r++) {
        if (!seen[r]) print "n/a"
        else if (kind[r] == "max") { top = 0; for (s in stages) if (gauge[r, s] > top) top = gauge[r, s]; print top }
        else if (kind[r] == "p99") print p99(r)
        else if (kind[r] == "avg") print (count[r] > 0 ? total[r] / count[r] * 1000 : "-")
        else print count[r] / (last - first) / divisor[r]
      }
    }' <(rows) "$1"/*/*.prom
}

compare() {
  local before after
  before=$(summarize "$1")
  after=$(summarize "$2")
  paste -d'|' <(printf '%s\n' 'run length, s' 'processes'; rows | cut -d'|' -f1) <(echo "$before") <(echo "$after") | awk -F'|' '
    function shown(x) { return x !~ /^[0-9]/ ? x : x >= 1000 ? sprintf("%.0f", x) : sprintf("%.4g", x) }
    BEGIN { printf "%-32s %12s %12s %9s\n", "", "before", "after", "change" }
    {
      change = $2 ~ /^[0-9]/ && $3 ~ /^[0-9]/ && $2 + 0 > 0 ? sprintf("%+.1f%%", ($3 - $2) * 100 / $2) : ""
      printf "%-32s %12s %12s %9s\n", $1, shown($2), shown($3), change
    }'
}

case "${1:-}" in
  snap) (( $# >= 2 )) || usage; shift; snap "$@" ;;
  compare) (( $# == 3 )) || usage; compare "$2" "$3" ;;
  *) usage ;;
esac
