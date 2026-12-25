#!/usr/bin/env bash
# 压测对比表的用例：喂样例快照，不起服。由 game-robot 的 SliceScriptsTest 带起来，也可以单独执行。
set -euo pipefail
cd "$(dirname "$0")/../../.."
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT

# 一份快照：目录 时刻 进程 启动时刻，正文从标准输入来
snapshot() {
  mkdir -p "$dir/$1/$2"
  { echo "process_start_time_seconds{application=\"x\"} $4"; cat; } > "$dir/$1/$2/$3.prom"
}
# 登录服：10 秒里 EnterGame 从 100 次到 $3 次、总耗时到 $4 秒，三格累计数是 $5 $6 $3
login() {
  snapshot "$1" "$2" game-login 1.7E9 <<EOF
# TYPE game_login_requests_seconds histogram
game_login_requests_seconds_bucket{application="game-login",method="EnterGame",result="ok",le="0.1"} $5
game_login_requests_seconds_bucket{application="game-login",method="EnterGame",result="ok",le="0.5"} $6
game_login_requests_seconds_bucket{application="game-login",method="EnterGame",result="ok",le="+Inf"} $3
game_login_requests_seconds_count{application="game-login",method="EnterGame",result="ok"} $3
game_login_requests_seconds_sum{application="game-login",method="EnterGame",result="ok"} $4
game_login_requests_seconds_count{application="game-login",method="Login",result="ok"} 7
process_cpu_time_ns_total{application="game-login"} $(($3 * 100000000))
EOF
}
scene() {
  snapshot "$1" "$2" "$3" "${5:-1.7E9}" <<EOF
game_scene_players{application="game-scene",scene_config="1"} $4
game_scene_players{application="game-scene",scene_config="2"} 1.0
EOF
}
# 对比表里名字为 $1 的那一行的三格，应当是 $2
row() {
  local got
  got=$(sed -n "s|^$1  *||p" "$dir/table" | tr -s ' ' | sed 's/ $//')
  [[ "$got" == "$2" ]] || { echo "$1：期望「$2」，得到「$got」" >&2; exit 1; }
}

login before 1000 100 10 50 90
login before 1010 200 30 140 190
login after 2000 100 10 50 90
login after 2010 300 30 210 290
for at in 1000 1005 1010; do scene before $at game-scene 20; scene before $at game-scene-2 $((at == 1005 ? 40 : 10)); done
for at in 2000 2010; do scene after $at game-scene 31; done
bash tools/local/stress-report.sh compare "$dir/before" "$dir/after" > "$dir/table"

row 'run length, s' '10 10 +0.0%'
row processes '3 2 -33.3%'
row 'players online, max' '62 32 -48.4%'          # 两个节点各两张图；中间那次最高
row 'enter game /s' '10 20 +100.0%'
row 'enter game avg, ms' '200 100 -50.0%'
row 'enter game p99, ms' '460 480 +4.3%'          # 增量 90/100/100 与 160/200/200：0.1 + 0.4×(99−90)/10、0.1 + 0.4×(198−160)/40
row 'logins /s' '0 0'
row 'login CPU, cores' '1 2 +100.0%'
row 'battle rooms, max' 'n/a n/a'

# 最后一格之外：只说比上一个界大；没有样本打 -
login slow 1000 100 10 50 90
login slow 1010 200 90 50 90
login idle 1000 100 10 50 90
login idle 1010 100 10 50 90
bash tools/local/stress-report.sh compare "$dir/slow" "$dir/idle" > "$dir/table"
row 'enter game p99, ms' '>500 -'
row 'enter game avg, ms' '800 -'

# 中途重启过、或少抓了一份：不出表
refused() {
  local rc=0
  bash tools/local/stress-report.sh compare "$dir/$1" "$dir/after" > "$dir/table" 2> "$dir/error" || rc=$?
  [[ $rc == 2 && ! -s "$dir/table" ]] && grep -qF "$2" "$dir/error" || { echo "$1：应当退出 2 并说明「$2」，得到 $rc：$(cat "$dir/error")" >&2; exit 1; }
}
scene restarted 1000 game-scene 5; scene restarted 1010 game-scene 5 1.8E9
refused restarted 'game-scene restarted or was not scraped'
scene missing 1000 game-scene 5; scene missing 1000 game-scene-2 5; scene missing 1010 game-scene 5
refused missing 'game-scene-2 restarted or was not scraped'
scene single 1000 game-scene 5
refused single 'needs at least two snapshots'
echo "stress report OK"
