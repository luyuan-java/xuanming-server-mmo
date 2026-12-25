#!/usr/bin/env bash
# 故障演练的判定用例：喂样例日志与阶段文件，不起服。由 game-robot 的 SliceScriptsTest 带起来，也可以单独执行。
set -euo pipefail
cd "$(dirname "$0")/../../.."
source tools/local/lib/fault-drill-verdicts.sh
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT

# 期望结论 $1，结果行里要有的一段 $2；断言完清空，给下一条用
expect() {
  local line
  line=$(result_line FAULT_DRILL "scenario=test")
  [[ "$line" == "FAULT_DRILL_$1 scenario=test"* && "$line" == *"$2"* ]] || { echo "期望 $1（$2），得到：$line" >&2; exit 1; }
  FAILURES=()
  INCONCLUSIVE=()
}
enter_result() {
  printf '{"at_ms":1,"elapsed_ms":21000,"enter_scene_failed_tip":3023,"entered":%s,"player_id":77,"saw_enter_scene_failed":%s,"sent_at_ms":1,"tips":[%s]}' "$1" "$2" "$3" > "$dir/enter.json"
}

echo '... role ownership still held, accepting now and letting the gate resend player=77 session=5 held_epoch=9' > "$dir/waited.log"
echo '... 玩家数据归属仍被持有，已请持有者让出，200ms 后重试夺权 player=77 session=5 held_epoch=9' > "$dir/retried.log"
echo '... 进游戏受理 player=77 gate=1 session=5 scene_node=2 scene=3 scene_config=1 owner_epoch=10' > "$dir/direct.log"
echo '... role ownership still held, accepting now and letting the gate resend player=770 session=5 held_epoch=9' > "$dir/other-player.log"
echo '... 进游戏失败：场景分配拒绝 player=77 tip=3023' > "$dir/rejected.log"
echo '... scene 链路断开，关闭其上的会话 session=5 player_id=77 node=1' > "$dir/gate.log"
echo '... 玩家进入断线保留 player=77 hosting=false afk_expires_at=0' > "$dir/scene.log"
: > "$dir/empty.log"

# 场景节点：一次进场、gate 断开过、login 等过 → 通过
enter_result true false ''
judge_scene_restart 77 "$dir/enter.json" 0 "$dir/waited.log" "$dir/gate.log"; expect PASS ''
judge_scene_restart 77 "$dir/enter.json" 0 "$dir/direct.log" "$dir/gate.log"; expect INCONCLUSIVE 'never waited'
judge_scene_restart 77 "$dir/enter.json" 0 "$dir/other-player.log" "$dir/gate.log"; expect INCONCLUSIVE 'never waited'
judge_scene_restart 77 "$dir/enter.json" 0 "$dir/waited.log" "$dir/empty.log"; expect FAIL 'never closed the connection'
judge_scene_restart 77 "$dir/enter.json" timeout "$dir/waited.log" "$dir/gate.log"; expect FAIL 'exited with timeout'
judge_scene_restart 77 "$dir/none.json" 1 "$dir/waited.log" "$dir/gate.log"; expect FAIL 'no result file'
judge_scene_restart 77 "$dir/enter.json" 0 "$dir/rejected.log" "$dir/gate.log"; expect FAIL 'login rejected the enter'
enter_result false true 3023
judge_scene_restart 77 "$dir/enter.json" 1 "$dir/waited.log" "$dir/gate.log"; expect FAIL 'tips=[3023] elapsed_ms=21000'

# gate：场景服保留过、login 请它让出过 → 通过
enter_result true false ''
judge_gate_orphan_lease 77 "$dir/enter.json" 0 "$dir/retried.log" "$dir/scene.log"; expect PASS ''
judge_gate_orphan_lease 77 "$dir/enter.json" 0 "$dir/direct.log" "$dir/scene.log"; expect INCONCLUSIVE 'already let go'
judge_gate_orphan_lease 77 "$dir/enter.json" 0 "$dir/retried.log" "$dir/empty.log"; expect FAIL 'connection-lost hold'

# 战斗服：11 是被击中的那一局，12 是重新开出来的
echo '{"at_ms":1,"battle_id":11}' > "$dir/battle.started.1.json"
echo '{"at_ms":2,"battle_id":12}' > "$dir/battle.started.2.json"
echo '{"at_ms":3,"battle_id":12,"round":2,"voided":1}' > "$dir/battle.finished.json"
echo '... [match] battle aborted: battle=11 cause=INSTANCE_GONE evidence=CONNECTION_REFUSED_AND_DEREGISTERED' > "$dir/match.log"
echo '... [match] battle aborted: battle=11 cause=DEADLINE evidence=NO_ROOM' > "$dir/deadline.log"
{ cat "$dir/match.log"; echo '... [match] battle aborted: battle=12 cause=CANCEL evidence=none'; } > "$dir/both.log"
judge_battle_crash after 0 "$dir" 11 "$dir/match.log"; expect PASS ''
judge_battle_crash during 0 "$dir" '' "$dir/match.log"; expect FAIL 'no battle was hit'
judge_battle_crash after 0 "$dir" 11 "$dir/deadline.log"; expect FAIL '11 DEADLINE'
judge_battle_crash after 0 "$dir" 11 "$dir/empty.log"; expect FAIL 'stays frozen'
judge_battle_crash after 0 "$dir" 11 "$dir/both.log"; expect FAIL 'finished normally on the client but match aborted it'
judge_battle_crash before 1 "$dir" '' "$dir/match.log"; expect FAIL 'exited with 1'

# 时限：作废晚于就绪时从作废起算
judge_battle_times 100 170 200 75; expect PASS ''
judge_battle_times 100 90 150 75; expect PASS ''
judge_battle_times 100 180 200 75; expect FAIL 'aborted 80s after'
judge_battle_times 100 0 170 75; expect FAIL 'needed 70s'
judge_battle_times 100 110 0 75; expect FAIL 'no new battle'
echo 'fault drill verdicts OK'
