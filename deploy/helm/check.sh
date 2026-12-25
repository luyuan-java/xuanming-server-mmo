#!/usr/bin/env bash
# deploy/helm 的两道检查，由 .github/workflows/k8s.yml 调用，本机也能照样跑；部署用的就是生产那套命令（game-ops deploy …）。
#   bash deploy/helm/check.sh charts    不要集群：静态守卫 → 渲染两套环境 → 对渲染结果再查一遍 → 生产样例过一遍部署前检查
#   bash deploy/helm/check.sh cluster   在一次性 kind 集群里真装一遍，跑机器人，再滚动、试新版本、弄崩、缩容、关区重开
# 前提：./mvnw -DskipTests package 打过 jar，有 helm 与带 PyYAML 的 python3；cluster 还要 docker、kind、kubectl 与约 16GB 内存。
# kubeconfig 用临时文件，不读也不改本机已有的；集群退出时删掉，过程与失败现场留在 ci-logs/。
set -euo pipefail
cd "$(dirname "$0")/../.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p ci-logs
values=deploy/helm/values
cluster=game-java-check
app=game-java
infra=game-java-infra
clients=game-clients   # 机器人在应用的 namespace 之外，和玩家一样受网络策略约束
ops=(java -jar game-ops/target/game-ops-*.jar deploy)
mapfile -t modules < <(sed -n '/define "game-lib.services"/,$s/^\(game-[a-z-]*\):$/\1/p' deploy/helm/game-lib/templates/_services.tpl)

# job 日志要登录才能看，匿名读得到的只有 annotation：失败原因写进去。$1 标题，$2 正文；换行与百分号按 workflow 命令的规则转义
annotate() {
  local text=${2//'%'/'%25'}
  text=${text//$'\r'/'%0D'}
  echo "::error title=$1::${text//$'\n'/'%0A'}"
}
fail() {
  annotate "$1" "$2"
  exit 1
}
# $1 标题，其余 = 命令；输出进 ci-logs/，失败时末尾几行进 annotation
step() {
  local title=$1
  local log="ci-logs/${title// /-}.log"
  shift
  echo "== $title"
  "$@" > "$log" 2>&1 || fail "$title" "$(tail -n 20 "$log")"
}
# 全部服务的镜像清单，形状同 release push 写出的 digests-vX.Y.Z.json。$1 仓库前缀，$2 tag
write_images() {
  local module
  echo 'images:' > "$work/images.yaml"
  for module in "${modules[@]}"; do echo "  $module: $1/$module:$2" >> "$work/images.yaml"; done
}

# 必须拒绝这些 helm template 参数，而且理由是 $1：因为别的原因失败不算
rejected() {
  local reason=$1 output
  shift
  if output=$(helm template wrong "$@" 2>&1); then fail "chart arguments" "accepted although $reason: $*"; fi
  [[ $output == *"$reason"* ]] || fail "chart arguments" "expected '$reason', got: $output"
}

check_charts() {
  step "chart guard self-test" python3 tools/k8s-chart-check.py --self-test
  step "chart guard" python3 tools/k8s-chart-check.py
  write_images registry.example/game 0123456789ab
  local chart
  for chart in game-platform game-canary game-zone; do step "vendor $chart" helm dependency update --skip-refresh "deploy/helm/$chart"; done

  local environment rendered platform zone grey
  for environment in ci prod.example; do
    rendered=ci-logs/rendered-$environment
    rm -rf "$rendered"
    platform=(--values "$values/$environment.yaml" --values "$work/images.yaml")
    zone=("${platform[@]}" --values deploy/helm/zones/zone-1.yaml)
    # 灰度区：只有它的 gate 认得试验副本
    grey=("${zone[@]}" --set "zoneId=2,services.game-gate.nodePortBase=30200,serviceDefaults.env.MMORPG_RELEASE_TRACK=canary")
    step "lint platform $environment" helm lint deploy/helm/game-platform "${platform[@]}"
    step "lint canary $environment" helm lint deploy/helm/game-canary "${platform[@]}"
    step "lint zone $environment" helm lint deploy/helm/game-zone "${zone[@]}"
    step "render platform $environment" helm template game-platform deploy/helm/game-platform --namespace "$app" "${platform[@]}" --output-dir "$rendered"
    step "render canary $environment" helm template game-canary deploy/helm/game-canary --namespace "$app" "${platform[@]}" --output-dir "$rendered"
    step "render zone $environment" helm template game-zone-1 deploy/helm/game-zone --namespace "$app" "${zone[@]}" --output-dir "$rendered"
    step "render canary zone $environment" helm template game-zone-2 deploy/helm/game-zone --namespace "$app" "${grey[@]}" --output-dir "$rendered/zone-2"
    find "$rendered" -name '*.yaml' -exec cat {} + > "$work/$environment.yaml"
    step "rendered charts $environment" python3 tools/k8s-chart-check.py --rendered "$work/$environment.yaml"
  done
  step "render infra" helm template game-infra deploy/helm/game-infra --namespace "$infra" --values "$values/ci.yaml"
  # 生产样例：每个服务的生产自检（与进程启动时同一份代码）加跨服务的一致性
  step "production preflight" "${ops[@]}" preflight --rendered "$work/prod.example.yaml" --profile prod

  # 装错地方、写错变量要当场报错
  rejected "zoneId belongs to a game-zone release" deploy/helm/game-platform "${zone[@]}"
  rejected "zoneId belongs to a game-zone release" deploy/helm/game-canary "${zone[@]}"
  rejected "zoneId is required" deploy/helm/game-zone "${platform[@]}"
  rejected "MMORPG_RELEASE_TRACK belongs in a zone file" deploy/helm/game-platform "${platform[@]}" --set serviceDefaults.env.MMORPG_RELEASE_TRACK=canary
  rejected "only these can run canary replicas" deploy/helm/game-canary "${platform[@]}" --set canary.game-data.replicas=1
  rejected "the upper bound of the stable service" deploy/helm/game-canary "${platform[@]}" --set canary.game-login.replicas=7
  rejected "cannot be set per environment" deploy/helm/game-zone "${zone[@]}" --set services.game-gate.env.DUBBO_CONSUMER_TIMEOUT=1000
  rejected "set tidb.* instead of SPRING_DATASOURCE_URL" deploy/helm/game-platform "${platform[@]}" --set services.game-mail.env.SPRING_DATASOURCE_URL=jdbc:mysql://tidb/game
  echo "K8S_CHARTS_OK services=${#modules[@]}"
}

# 4 个一批；tag 取提交前 12 位，部署前检查只认这种
build_images() {
  printf '%s\n' "${modules[@]}" game-robot | xargs -P 4 -I '{}' docker build --quiet --provenance=false --file deploy/docker/Dockerfile \
    --build-arg 'MODULE={}' --build-arg "GAME_BUILD_COMMIT=$commit" --tag "game-java/{}:${commit:0:12}" .
}

# 等一个跑完就退出的 Pod，日志落盘；成功返回 0。$1 Pod
finished() {
  local phase='' deadline=$((SECONDS + 300))
  until [[ $phase == Succeeded || $phase == Failed ]] || (( SECONDS > deadline )); do
    sleep 2
    phase=$(kubectl --namespace "$clients" get pod "$1" --output 'jsonpath={.status.phase}' || true)
  done
  kubectl --namespace "$clients" logs "$1" > "ci-logs/$1.log" 2>&1 || true
  [[ $phase == Succeeded ]]
}
# $1 场景，$2 Pod 名（也是日志名）
robot() {
  kubectl --namespace "$clients" run "$2" --image="$robot_image" --restart=Never --env=JDK_JAVA_OPTIONS=-Xmx256m \
    --env="GAME_LOGIN_DEV_PASSWORD=$dev_password" -- "$1" --gateway "http://game-gateway.$app:18081" > /dev/null || return 1
  finished "$2"
}
# 试验副本替客户端处理过几条登录消息
canary_logins() {
  kubectl --namespace "$app" exec game-login-canary-0 --container game-login -- curl -fsS http://127.0.0.1:18101/actuator/prometheus \
    | awk '/^game_login_requests_seconds_count/ {sum += $NF} END {print int(sum)}'
}
must_robot() {
  echo "== robot $1"
  robot "$1" "$2" || fail "robot $1" "$(tail -n 20 "ci-logs/$2.log" 2>&1 || true)"
}

# 没就绪的 Pod 各说一句：容器状态与最后几行日志
unready_pods() {
  local pod
  kubectl --namespace "$app" get pods --no-headers | awk '{split($2, ready, "/")} ready[1] != ready[2] && $3 != "Completed" {print $1}' | head -n 5 \
    | while read -r pod; do
      echo "--- $pod"
      kubectl --namespace "$app" get pod "$pod" --output 'jsonpath={range .status.initContainerStatuses[*]}{.name}{" "}{.state}{"\n"}{end}{range .status.containerStatuses[*]}{.name}{" "}{.state}{" "}{.lastState}{"\n"}{end}'
      kubectl --namespace "$app" logs "$pod" --all-containers --ignore-errors --tail=8 2>&1
    done
}
finish_cluster() {
  local result=$?
  trap - EXIT
  if (( result != 0 )); then annotate "pods that are not ready" "$(unready_pods 2>&1 || true)"; fi
  kubectl get pods,jobs --all-namespaces --output wide > ci-logs/objects.txt 2>&1 || true
  kubectl get events --all-namespaces --sort-by=.lastTimestamp > ci-logs/events.txt 2>&1 || true
  kind export logs ci-logs/kind --name "$cluster" > /dev/null 2>&1 || true
  kind delete cluster --name "$cluster" || true
  rm -rf "$work"
  exit "$result"
}

check_cluster() {
  export KUBECONFIG=$work/kubeconfig
  commit=$(git rev-parse HEAD)
  robot_image=game-java/game-robot:${commit:0:12}
  write_images game-java "${commit:0:12}"
  # 每次随机；集群用完就删
  local name
  for name in redis_password dev_password schema_password operator_password granter_password; do
    printf -v "$name" '%s' "$(openssl rand -hex 24)"
    [[ -z ${GITHUB_ACTIONS:-} ]] || echo "::add-mask::${!name}"
  done

  step "build images" build_images
  # 已经有同名集群时在这里停下：装陷阱之前失败，不会把别人的集群删掉
  step "create cluster" kind create cluster --name "$cluster" --wait 180s
  trap finish_cluster EXIT
  local images
  mapfile -t images < <(sed -n 's/^  .*: //p' "$work/images.yaml")
  step "load images" kind load docker-image --name "$cluster" "${images[@]}" "$robot_image"

  # ---- 外接依赖：生产由外部提供，这里用 game-infra
  kubectl create namespace "$infra"
  kubectl create namespace "$clients"
  kubectl create namespace "$app"
  # 应用的 Pod 要过得了最严的一档
  kubectl label namespace "$app" pod-security.kubernetes.io/enforce=restricted
  kubectl --namespace "$infra" create secret generic game-infra-secrets --from-env-file=<(printf '%s\n' \
    "REDIS_PASSWORD=$redis_password" "TIDB_ROOT_PASSWORD=$(openssl rand -hex 24)" "MMORPG_SQL_SCHEMA_PASSWORD=$schema_password" \
    "MMORPG_SQL_OPERATOR_PASSWORD=$operator_password" "MMORPG_SQL_GRANTER_PASSWORD=$granter_password" "MMORPG_SQL_MAINTENANCE_PASSWORD=$(openssl rand -hex 24)" \
    "MMORPG_SQL_REPAIR_PASSWORD=$(openssl rand -hex 24)")
  step "install infra" helm upgrade --install game-infra deploy/helm/game-infra --namespace "$infra" --values "$values/ci.yaml" --wait --timeout 15m

  # ---- 首次安装与开区
  local target=(--context "kind-$cluster" --namespace "$app")
  local admin=("${target[@]}" --operator ci --zone 1)
  local chart=(--values "$values/ci.yaml,$work/images.yaml" --profile dev)
  step "deploy secrets" "${ops[@]}" secrets "${target[@]}" "${chart[@]}" --zones 1 --env-file - <<EOF_SECRETS
GAME_REDIS_PASSWORD=$redis_password
GAME_LOGIN_DEV_PASSWORD=$dev_password
MMORPG_SQL_SCHEMA_PASSWORD=$schema_password
MMORPG_SQL_OPERATOR_PASSWORD=$operator_password
MMORPG_SQL_GRANTER_PASSWORD=$granter_password
EOF_SECRETS
  step "platform-up" "${ops[@]}" platform-up "${target[@]}" "${chart[@]}"
  step "zone-open" "${ops[@]}" zone-open "${admin[@]}" "${chart[@]}" --name ci
  free -m | tee ci-logs/memory.txt

  # ---- 真客户端：前六个 compose 冒烟里也跑；后四个走遍服务间调用，cross-node 要两台 scene
  local scenario
  for scenario in smoke token reconnect bag currency attribute friend chat guild cross-node; do must_robot "$scenario" "robot-$scenario"; done

  # ---- 网络策略：客户端入口通，内部 RPC 与管理端口从外面连不上
  echo "== network policy"
  # shellcheck disable=SC2016  # 单引号里的变量由 Pod 里的 bash 展开
  kubectl --namespace "$clients" run network-policy --image="$robot_image" --restart=Never --command -- bash -c '
    connects() { timeout 5 bash -c "exec 3<>/dev/tcp/$1/$2" 2> /dev/null; }
    connects "game-gateway.$0" 18081 || { echo "the gateway is not reachable"; exit 1; }
    for target in game-login-0:20881 game-data:18106 game-gm-admin:18128; do
      host=${target%:*}.$0
      getent hosts "$host" > /dev/null || { echo "$host does not resolve"; exit 1; }
      ! connects "$host" "${target#*:}" || { echo "$target is reachable from outside"; exit 1; }
    done' "$app"
  finished network-policy || fail "network policy" "$(cat ci-logs/network-policy.log)"

  # ---- 滚动：game-login 两个副本逐台换，期间登录一次都不能失败
  echo "== rolling game-login"
  kubectl --namespace "$app" rollout restart statefulset/game-login
  kubectl --namespace "$app" rollout status statefulset/game-login --timeout=15m > ci-logs/rollout-login.log 2>&1 &
  local rollout=$! runs=0 failures=0
  while kill -0 "$rollout" 2> /dev/null; do
    runs=$((runs + 1))
    robot smoke "roll-$runs" || failures=$((failures + 1))
  done
  wait "$rollout" || fail "rolling game-login" "$(cat ci-logs/rollout-login.log)"
  (( runs > 0 && failures == 0 )) || fail "rolling game-login" "$failures of $runs robot runs failed while the replicas were replaced; see ci-logs/roll-*.log"

  # ---- 试新版本：登录服另起一个试验副本，1 区换成灰度轨道（gate 先排空、scene 先疏散，逐台换），玩家的登录要真落到它上面；
  #      撤掉它之后 gate 不重启，登录照常。轨道平时写在区文件里，这里不改检出的文件，用一份额外的 values；最后关区重开时回到稳定轨道
  echo 'services: {game-gate: {env: {MMORPG_RELEASE_TRACK: canary}}, game-scene: {env: {MMORPG_RELEASE_TRACK: canary}}}' > "$work/grey.yaml"
  step "canary-up" "${ops[@]}" canary-up "${target[@]}" "${chart[@]}"
  step "zone-apply" "${ops[@]}" zone-apply "${admin[@]}" --values "$values/ci.yaml,$work/images.yaml,$work/grey.yaml" --profile dev
  step "gate-roll" "${ops[@]}" gate-roll "${admin[@]}"
  step "scene-roll" "${ops[@]}" scene-roll "${admin[@]}"
  must_robot smoke canary
  local logins
  logins=$(canary_logins)
  (( logins > 0 )) || fail "canary" "no login reached game-login-canary-0"
  step "canary-down" "${ops[@]}" canary-down "${target[@]}"
  must_robot smoke after-canary

  # ---- 弄崩一个写库进程：它的启动授权只能用一次，要由 game-sql-pod-reaper 换掉整个 Pod，没有人插手
  echo "== replace a crashed pod"
  local before now='' deadline=$((SECONDS + 600))
  before=$(kubectl --namespace "$app" get pod game-mail-0 --output 'jsonpath={.metadata.uid}')
  kubectl --namespace "$app" exec game-mail-0 --container game-mail -- bash -c 'kill 1' || true
  until [[ $now == *" True" && $now != "$before"* ]]; do
    (( SECONDS < deadline )) || fail "replace a crashed pod" "game-mail-0 did not come back within 10 minutes: $now"
    sleep 5
    now=$(kubectl --namespace "$app" get pod game-mail-0 --output 'jsonpath={.metadata.uid} {.status.conditions[?(@.type=="Ready")].status}' 2>&1 || true)
  done

  # ---- 缩容收尾：缩掉的副本最后登记的那一代写者要结束掉
  echo "== retire a removed writer slot"
  kubectl --namespace "$app" scale statefulset/game-login --replicas=1
  kubectl --namespace "$app" wait --for=delete pod/game-login-1 --timeout=180s
  kubectl --namespace "$app" create job retire-login --from=cronjob/game-sql-slot-retirer
  kubectl --namespace "$app" wait --for=condition=complete job/retire-login --timeout=300s
  kubectl --namespace "$app" logs job/retire-login > ci-logs/retire-login.log
  grep -q 'workload=game-login .*pending=0 .*failed=0' ci-logs/retire-login.log || fail "retire a removed writer slot" "$(cat ci-logs/retire-login.log)"

  # ---- 重跑一次全局发布：库步骤能重复执行，副本数回到 2；再关区、重开
  step "platform-up again" "${ops[@]}" platform-up "${target[@]}" "${chart[@]}"
  step "zone-close" "${ops[@]}" zone-close "${admin[@]}"
  step "zone-open again" "${ops[@]}" zone-open "${admin[@]}" "${chart[@]}"
  must_robot smoke after-reopen
  free -m | tee -a ci-logs/memory.txt
  echo "K8S_CLUSTER_OK services=${#modules[@]} rolling_runs=$runs canary_logins=$logins"
}

case "${1:-}" in
  charts) check_charts ;;
  cluster) check_cluster ;;
  *) echo "usage: bash deploy/helm/check.sh charts|cluster" >&2; exit 2 ;;
esac
