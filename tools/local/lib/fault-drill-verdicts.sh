# 故障演练的判定（tools/local/fault-drill.sh source 它）：只吃日志文本与机器人的阶段文件，不碰进程，不起服也能测
# （tools/local/tests/fault-drill-verdicts.sh）。不符合期望的往 FAILURES 追加一句，没走到要演练的那条路径往 INCONCLUSIVE 追加一句。

FAILURES=()
INCONCLUSIVE=()

# 认的日志原文（第一个占位符之前的那一段）。名字的前缀是写它的模块，game-robot 的 SliceScriptsTest 核对它们仍在那个模块的源码里。
LOGIN_LOG_HELD='role ownership still held, accepting now and letting the gate resend player='
LOGIN_LOG_CLAIM_RETRY='后重试夺权 player='
GATE_LOG_SCENE_GONE='scene 链路断开，关闭其上的会话 session='
SCENE_LOG_ENTERED='玩家进场 player='
SCENE_LOG_HELD='玩家进入断线保留 player='
BATTLE_LOG_FAULT_ARMED='[FaultPoint] armed: '
BATTLE_LOG_FAULT_FIRED=' fired: battle_id='
MATCH_LOG_ABORTED='[match] battle aborted: battle='

# 文件 $1 里有没有同时含原文 $2 与正则 $3 的行
log_has() {
  grep -F -- "$2" "$1" 2>/dev/null | grep -E -- "$3" > /dev/null
}

# 阶段文件（机器人写的单层 JSON）$1 里字段 $2 的值；没有文件或没有这个字段输出空串
phase_field() {
  [[ -f "$1" ]] || return 0
  sed -nE 's/.*"'"$2"'":("[^"]*"|\[[^]]*\]|[^,}]*).*/\1/p' "$1" | tr -d '"'
}

# 只发一次的 EnterGame 有没有进去。$1 玩家号，$2 结果文件，$3 机器人退出码，$4 login 从这条腿启动起的日志
judge_enter() {
  local player=$1 result=$2 status=$3 login_log=$4 line
  if [[ ! -f "$result" ]]; then
    FAILURES+=("the enter-once robot leg left no result file: it never sent EnterGame")
  else
    [[ "$(phase_field "$result" entered)" == true ]] \
      || FAILURES+=("the first EnterGame did not enter the scene: tips=$(phase_field "$result" tips) elapsed_ms=$(phase_field "$result" elapsed_ms)")
    [[ "$(phase_field "$result" saw_enter_scene_failed)" != true ]] \
      || FAILURES+=("the client received the enter-scene-failed tip $(phase_field "$result" enter_scene_failed_tip)")
  fi
  [[ "$status" == 0 ]] || FAILURES+=("the enter-once robot leg exited with $status")
  while IFS= read -r line; do
    FAILURES+=("login rejected the enter: ${line:0:240}")
  done < <(grep -E "(进游戏失败|进游戏拒绝|enter game rejected).* player=$player([^0-9]|$)" "$login_log" 2>/dev/null)
}

# login 有没有替玩家 $1 等过归属（$2 login 日志）：等过，才算走到了要演练的路径
login_waited() {
  log_has "$2" "$LOGIN_LOG_HELD" "player=$1 " || log_has "$2" "$LOGIN_LOG_CLAIM_RETRY" "player=$1 "
}

# 强杀场景节点之后：gate 要断开留在线上的连接（不然真实客户端一直停在冻住的画面上），玩家第一次进场就成功。
# 参数同 judge_enter，$5 是 gate 从杀进程起的日志
judge_scene_restart() {
  judge_enter "$1" "$2" "$3" "$4"
  log_has "$5" "$GATE_LOG_SCENE_GONE" "player_id=$1 " \
    || FAILURES+=("the gate never closed the connection of player $1 after the scene node was gone: a real client would be stuck on a frozen picture")
  login_waited "$1" "$4" \
    || INCONCLUSIVE+=("login never waited for the ownership of player $1: the lease of the killed scene node had already expired, run the slice with GAME_SCENE_NODES=2")
}

# 强杀 gate 之后：场景服替玩家保留着实体，重登时 login 请它让出，玩家第一次进场就成功。参数同 judge_enter，$5 是场景服从杀进程起的日志
judge_gate_orphan_lease() {
  judge_enter "$1" "$2" "$3" "$4"
  log_has "$5" "$SCENE_LOG_HELD" "player=$1 " \
    || FAILURES+=("the scene node never put player $1 into the connection-lost hold after the gate was killed")
  login_waited "$1" "$4" \
    || INCONCLUSIVE+=("login never waited for the ownership of player $1: the scene node had already let go when the robot entered (the gate took too long to come back)")
}

# match 日志 $1 里被作废的局，每行「battle_id cause」
aborted_battles() {
  sed -nE 's/.*\[match\] battle aborted: battle=([0-9]+) cause=([A-Z_]+) .*/\1 \2/p' "$1" 2>/dev/null
}

# 战斗服崩溃的一格：被击中的那一局因「实例不在了」提前作废，玩家重新开出一局并正常打完，开过的局没有一局冻着。
# $1 时点（before / during / after），$2 机器人退出码，$3 阶段文件目录，$4 被击中的那一局（before 为空），$5 match 日志
judge_battle_crash() {
  local point=$1 status=$2 dir=$3 focus=$4 match_log=$5 finished aborted file battle
  finished=$(phase_field "$dir/battle.finished.json" battle_id)
  aborted=$(aborted_battles "$match_log")
  [[ "$status" == 0 && -n "$finished" ]] || FAILURES+=("the participant never finished a battle normally after the crash (robot leg exited with $status)")
  if [[ -n "$finished" ]] && grep -q "^$finished " <<< "$aborted"; then
    FAILURES+=("battle $finished finished normally on the client but match aborted it")
  fi
  for file in "$dir"/battle.started.*.json; do
    battle=$(phase_field "$file" battle_id)
    [[ -z "$battle" || "$battle" == "$finished" ]] || grep -q "^$battle " <<< "$aborted" \
      || FAILURES+=("battle $battle started but was neither finished nor aborted: it stays frozen until the deadline")
  done
  if [[ "$point" != before ]]; then
    if [[ -z "$focus" ]]; then
      FAILURES+=("no battle was hit by the crash")
    elif ! grep -qx "$focus INSTANCE_GONE" <<< "$aborted"; then
      FAILURES+=("battle $focus was on the crashed battle node but match did not abort it because the instance is gone: $(grep "^$focus " <<< "$aborted" || echo 'not aborted')")
    fi
  fi
}

# 这一格的时限，单位都是同一个秒表的读数，0 = 没发生。$1 补起的服就绪，$2 作废，$3 开出新的一局，$4 作废最晚在就绪后多少秒
judge_battle_times() {
  local ready=$1 aborted=$2 started=$3 limit=$4 from=$1
  (( aborted == 0 || aborted - ready <= limit )) || FAILURES+=("the battle was aborted $((aborted - ready))s after the restarted servers were ready, limit ${limit}s")
  (( aborted <= ready )) || from=$aborted
  if (( started == 0 )); then
    FAILURES+=("no new battle started after the crash")
  elif (( started - from > 60 )); then
    FAILURES+=("the participant needed $((started - from))s to start a new battle, limit 60s")
  fi
}

# 结论：有不符合期望的是 FAIL，没走到的是 INCONCLUSIVE，否则 PASS
verdict_outcome() {
  if (( ${#FAILURES[@]} > 0 )); then echo FAIL; elif (( ${#INCONCLUSIVE[@]} > 0 )); then echo INCONCLUSIVE; else echo PASS; fi
}

# 结果行：$1 行首（FAULT_DRILL / FAULT_DRILL_CELL），其余是 key=value
result_line() {
  local prefix=$1 reasons="" reason
  shift
  for reason in ${FAILURES[@]+"${FAILURES[@]}"} ${INCONCLUSIVE[@]+"${INCONCLUSIVE[@]}"}; do
    reasons+="${reasons:+ || }$reason"
  done
  echo "${prefix}_$(verdict_outcome) $*${reasons:+ reasons=$reasons}"
}
