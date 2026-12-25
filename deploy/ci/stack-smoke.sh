#!/usr/bin/env bash
# 独立的 CI compose 项目；退出时只清理本项目，不触碰已有开发或其他会话资源。
# 次序见 docs/porting/deploy-ci-spec.md §4.5：配置核对 → 构建 → 镜像断言 → 迁移后起整栈 → 版本断言 → robot → 存活 → 停机断言。
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${GITHUB_RUN_ID:?此入口只用于一次性 CI}"
: "${GITHUB_RUN_ATTEMPT:?}"
: "${GAME_BUILD_COMMIT:?}"
: "${GAME_BUILD_CONTRACT:?}"
project="java-stack-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}"
compose=(docker compose -p "$project" -f deploy/compose/stack.yaml)
SERVICE_COUNT=20
SCENARIOS=(smoke token movement audit trade reconnect bag currency attribute)
mkdir -p ci-logs
cleanup() {
  local result=$?
  trap - EXIT
  "${compose[@]}" ps -a > ci-logs/stack-ps.txt 2>&1 || true
  "${compose[@]}" logs --no-color --timestamps > ci-logs/stack.log 2>&1 || true
  "${compose[@]}" down -v --remove-orphans > ci-logs/stack-down.log 2>&1 || result=1
  if (( result != 0 )); then echo "::error title=Java整栈冒烟失败::见 stack 日志与逐场景 robot 输出"; fi
  exit "$result"
}
trap cleanup EXIT
# job 日志要登录才能看，匿名读得到的只有 annotation：失败时把原因写进去。$1 标题，$2 正文；换行与百分号按 workflow 命令的规则转义
fail() {
  local text=${2//'%'/'%25'}
  text=${text//$'\r'/'%0D'}
  echo "::error title=$1::${text//$'\n'/'%0A'}"
  exit 1
}

"${compose[@]}" --profile tools config --format json | java tools/StackCheck.java
# 双区覆盖文件平时没有人起：至少每次都合成一遍核对。合成结果里有秘密，只经管道传，不落进要上传的 ci-logs
"${compose[@]}" -f deploy/compose/two-zones.yaml config --format json | java tools/StackCheck.java --two-zones
# 必填命名空间与秘密不得默默回落到本机默认配置。
if env -u GAME_NAMESPACE docker compose -p "$project" -f deploy/compose/stack.yaml config -q >/dev/null 2>&1; then
  fail "stack.yaml" "config passes without GAME_NAMESPACE"
fi
if env -u GAME_NODE_LINK_SECRET docker compose -p "$project" -f deploy/compose/stack.yaml config -q >/dev/null 2>&1; then
  fail "stack.yaml" "config passes without GAME_NODE_LINK_SECRET"
fi
# 发布流水线先出好镜像再来：冒烟跑的就是要发布的那一批，不许在这里重新构建
if [[ -z "${GAME_STACK_PREBUILT:-}" ]]; then
  "${compose[@]}" --profile tools build --pull > ci-logs/stack-build.log 2>&1 || fail "image build" "$(tail -n 20 ci-logs/stack-build.log)"
fi

# 镜像断言：每个镜像都由本次提交构建（label 与 /app/BUILD_INFO 说的是同一个提交），以固定的非 root 用户运行
mapfile -t images < <("${compose[@]}" --profile tools config --images | grep '/game-' | sort -u)
(( ${#images[@]} == SERVICE_COUNT + 1 )) || fail "image list" "expected $((SERVICE_COUNT + 1)) images, got ${#images[@]}: ${images[*]}"
for image in "${images[@]}"; do
  label=$(docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.revision"}} {{.Config.User}}' "$image")
  stamp=$(docker run --rm --entrypoint cat "$image" /app/BUILD_INFO | sed -n 's/^commit=//p')
  [[ "$label $stamp" == "$GAME_BUILD_COMMIT 10001:10001 $GAME_BUILD_COMMIT" ]] \
    || fail "image $image" "revision, user and BUILD_INFO commit are \"$label $stamp\", expected $GAME_BUILD_COMMIT 10001:10001 $GAME_BUILD_COMMIT"
done

"${compose[@]}" up -d --wait --wait-timeout 720 > ci-logs/stack-up.log 2>&1 || fail "stack up" "$(tail -n 20 ci-logs/stack-up.log)"

# 版本断言：在跑的进程自报的提交与契约就是本次构建的。管理端口取自各服务自己的健康检查
mapfile -t services < <("${compose[@]}" ps --services | grep '^game-')
(( ${#services[@]} == SERVICE_COUNT )) || fail "running services" "expected $SERVICE_COUNT, got ${#services[@]}: ${services[*]}"
for service in "${services[@]}"; do
  container=$("${compose[@]}" ps -q "$service")
  port=$(docker inspect -f '{{json .Config.Healthcheck.Test}}' "$container" | sed -nE 's#.*127\.0\.0\.1:([0-9]+)/actuator.*#\1#p')
  info=$(docker exec "$container" curl -fsS "http://127.0.0.1:$port/actuator/info") || fail "$service /actuator/info" "no answer on management port ${port:-unknown}"
  [[ "$info" == *"\"commit\":\"$GAME_BUILD_COMMIT\""* && "$info" == *"\"contract\":\"$GAME_BUILD_CONTRACT\""* ]] \
    || fail "$service /actuator/info" "expected commit $GAME_BUILD_COMMIT and contract $GAME_BUILD_CONTRACT, got $info"
done

for scenario in "${SCENARIOS[@]}"; do
  "${compose[@]}" --profile tools run --rm --no-deps game-robot "$scenario" \
    --gateway http://game-gateway:18081 --scene-admin-url http://game-scene:18104 \
    --scene-metrics-url http://game-scene:18104 --data-url http://game-data:18106 \
    --trade-admin-url http://game-trade:18111 \
    > "ci-logs/robot-$scenario.log" 2>&1 || fail "robot $scenario" "$(tail -n 20 "ci-logs/robot-$scenario.log")"
done
# 运行过真实客户端后再看状态，不能只以端口曾开放一次证明整栈仍存活。
"${compose[@]}" ps --format json > ci-logs/stack-status.jsonl
java tools/StackCheck.java --status ci-logs/stack-status.jsonl --expected "$SERVICE_COUNT"

# 停机断言：宽限期够 scene 写完最后一次存盘。被 SIGKILL 掐断的退出码是 137，正常收 SIGTERM 退出是 143
scene=$("${compose[@]}" ps -q game-scene)
"${compose[@]}" stop game-scene > ci-logs/stack-stop-scene.log 2>&1
code=$(docker inspect -f '{{.State.ExitCode}}' "$scene")
[[ "$code" != 137 ]] || fail "game-scene stop" "killed before it finished shutting down (exit code 137); the final save may be lost"
echo "JAVA_STACK_OK services=$SERVICE_COUNT scenarios=${#SCENARIOS[@]} scene_exit=$code"
