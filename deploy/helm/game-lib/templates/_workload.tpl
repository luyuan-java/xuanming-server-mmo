{{- /*
一个服务进程的 StatefulSet。20 个服务都用它，不用 Deployment：连库的要按 Pod 序号占写者槽位，gate / battle 要按序号给客户端地址，
其余的每个副本也要一个固定 IP 的 Service（调用方的 Dubbo 只解析一次地址）。
*/ -}}
{{- define "game-lib.workload" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- $name := include "game-lib.workloadName" . -}}
{{- $database := has "database" $svc.uses -}}
{{- $sessions := or $svc.clientPort $svc.nodePorts -}}
{{- $script := include "game-lib.entrypoint" . -}}
{{- include "game-lib.checkClientAccess" . -}}
{{- include "game-lib.checkEnv" . -}}
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: {{ $name }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.labels" . | nindent 4 }}
spec:
  serviceName: {{ $name }}
  podManagementPolicy: Parallel
  {{- if not $svc.autoscale }}
  replicas: {{ int $svc.replicas }}
  {{- end }}
  revisionHistoryLimit: 5
  # 新副本就绪后再等一会儿才换下一个：调用方最多 5 秒重连一次，换得太快会出现一个副本都连不上的窗口
  minReadySeconds: 15
  updateStrategy:
    # gate 与 scene 要先排空再换，由 game-ops deploy gate-roll / scene-roll 逐台删 Pod
    type: {{ ternary "OnDelete" "RollingUpdate" (default false $svc.zonal) }}
  selector:
    matchLabels: {{- include "game-lib.selectorLabels" . | nindent 6 }}
  template:
    metadata:
      labels:
        {{- include "game-lib.labels" . | nindent 8 }}
        {{- if $database }}
        game/sql-writer: "true"
        {{- end }}
      annotations:
        # Secret 的 resourceVersion：换了秘密要跟着滚一次
        game/secrets-revision: {{ $root.Values.secretsRevision | default "" | quote }}
    spec:
      enableServiceLinks: false
      automountServiceAccountToken: false
      {{- if $database }}
      serviceAccountName: game-sql-writer{{ include "game-lib.releaseSuffix" $root }}
      {{- end }}
      terminationGracePeriodSeconds: {{ int $svc.terminationGracePeriodSeconds }}
      securityContext: {{- include "game-lib.podSecurityContext" $root | nindent 8 }}
      {{- include "game-lib.podOptions" $root | nindent 6 }}
      topologySpreadConstraints:
        {{- range $key := list "kubernetes.io/hostname" "topology.kubernetes.io/zone" }}
        - maxSkew: 1
          topologyKey: {{ $key }}
          whenUnsatisfiable: ScheduleAnyway
          labelSelector:
            matchLabels: {{- include "game-lib.selectorLabels" (list $root $module) | nindent 14 }}
        {{- end }}
      {{- if $database }}
      initContainers: {{- include "game-lib.registerWriterSlot" . | nindent 8 }}
      {{- end }}
      containers:
        - name: {{ $module }}
          image: {{ include "game-lib.image" . }}
          imagePullPolicy: IfNotPresent
          {{- if $script }}
          command: [bash, -ec]
          args:
            - |
              {{- $script | nindent 14 }}
              exec java -jar /app/app.jar
          {{- end }}
          securityContext: {{- include "game-lib.containerSecurityContext" $root | nindent 12 }}
          env: {{- include "game-lib.env" . | nindent 12 }}
          ports:
            - {name: mgmt, containerPort: {{ int $svc.managementPort }}}
            {{- if and $svc.httpPort (ne (int $svc.httpPort) (int $svc.managementPort)) }}
            - {name: http, containerPort: {{ int $svc.httpPort }}}
            {{- end }}
            {{- with $svc.rpcPort }}
            - {name: rpc, containerPort: {{ int . }}}
            {{- end }}
            {{- with $svc.clientPort }}
            - {name: client, containerPort: {{ int . }}}
            {{- end }}
            {{- range $port, $number := $svc.nodePorts }}
            - {name: {{ $port }}, containerPort: {{ int $number }}}
            {{- end }}
          startupProbe:
            httpGet: {path: /actuator/health/liveness, port: mgmt}
            periodSeconds: 5
            timeoutSeconds: 3
            failureThreshold: {{ div (int $root.Values.startupSeconds) 5 }}
          livenessProbe:
            httpGet: {path: /actuator/health/liveness, port: mgmt}
            periodSeconds: 10
            timeoutSeconds: 3
            failureThreshold: 3
          readinessProbe:
            httpGet: {path: /actuator/health/readiness, port: mgmt}
            periodSeconds: 5
            timeoutSeconds: 3
            failureThreshold: 3
          {{- if not $sessions }}
          lifecycle:
            # 等 Service 把本 Pod 摘掉再开始停，这期间照常应答
            preStop: {exec: {command: [sleep, "5"]}}
          {{- end }}
          resources:
            requests:
              cpu: {{ $svc.cpu }}
              memory: {{ $svc.memoryRequest | default $svc.memory }}
            limits:
              memory: {{ required (printf "services.%s.memory is required" $module) $svc.memory }}
          volumeMounts:
            {{- include "game-lib.scratchMounts" $root | nindent 12 }}
            # 启动时向 API server 对表（ClockCheck）要验它的证书；除了要查 Pod 的服务，只给集群 CA、不给令牌
            - {name: {{ ternary "cluster-token" "cluster-ca" (hasKey $svc "podNamespaceVar") }}, mountPath: /var/run/secrets/kubernetes.io/serviceaccount, readOnly: true}
            {{- if $database }}
            - {name: sql-grant, mountPath: /run/sql-writer/grant, readOnly: true}
            - {name: sql-consume, mountPath: /run/sql-writer/consume}
            {{- end }}
      volumes:
        {{- include "game-lib.scratchVolumes" $root | nindent 8 }}
        {{- if not $svc.podNamespaceVar }}
        - name: cluster-ca
          configMap: {name: kube-root-ca.crt, items: [{key: ca.crt, path: ca.crt}]}
        {{- end }}
        {{- if $database }}
        {{- include "game-lib.writerVolumes" . | nindent 8 }}
        {{- end }}
{{- end -}}

{{- /* 这几个变量在环境文件里改了也起得来，但会悄悄弄坏别处定好的关系，所以当场拒绝。 */ -}}
{{- define "game-lib.checkEnv" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- if and (not $svc.zonal) (eq (include "game-lib.track" $root) "stable") (hasKey $svc.env "MMORPG_RELEASE_TRACK") -}}
{{- fail (printf "%s: MMORPG_RELEASE_TRACK belongs in a zone file; to try a new version of a global service use game-ops deploy canary-up" $module) -}}
{{- end -}}
{{- range $variable, $unused := $svc.env -}}
{{- if regexMatch "^DUBBO_.*TIMEOUT" $variable -}}
{{- fail (printf "%s: %s cannot be set per environment; a caller has to wait longer than the service it calls, change both in their application.yaml" $module $variable) -}}
{{- end -}}
{{- end -}}
{{- if hasKey $svc.env "SPRING_DATASOURCE_URL" -}}
{{- fail (printf "%s: set tidb.* instead of SPRING_DATASOURCE_URL, which would drop the session settings of the default URL" $module) -}}
{{- end -}}
{{- end -}}

{{- /* podNamespaceVar 的服务查 Pod 的只读权限。写库的服务共用一个账号，但主容器里有令牌的只有它自己。 */ -}}
{{- define "game-lib.podReader" -}}
{{- $root := index . 0 -}}
{{- $name := printf "%s-pod-reader" (include "game-lib.workloadName" .) -}}
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: {{ $name }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.labels" . | nindent 4 }}
rules:
  - {apiGroups: [""], resources: [pods], verbs: [list]}
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: {{ $name }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.labels" . | nindent 4 }}
roleRef: {apiGroup: rbac.authorization.k8s.io, kind: Role, name: {{ $name }}}
subjects:
  - {kind: ServiceAccount, name: game-sql-writer{{ include "game-lib.releaseSuffix" $root }}, namespace: {{ $root.Release.Namespace }}}
{{- end -}}

{{- /* 起进程之前要在容器里算的东西；没有就是空串，直接用镜像自己的 ENTRYPOINT。 */ -}}
{{- define "game-lib.entrypoint" -}}
{{- $root := index . 0 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- if has "database" $svc.uses -}}
{{ include "game-lib.takeWriterGrant" . }}
{{ end -}}
{{- if and $svc.clientPort (ne $root.Values.clientAccess.mode "podIP") -}}
ordinal="${POD_NAME##*-}"
export {{ $svc.clientHostVar }}="${CLIENT_HOST//\{ordinal\}/$ordinal}"
{{- if ne $root.Values.clientAccess.mode "loadBalancer" }}
export {{ $svc.clientPortVar }}="$((CLIENT_NODE_PORT_BASE + ordinal))"
{{- end }}
{{- end -}}
{{- end -}}

{{- define "game-lib.env" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- $mode := $root.Values.clientAccess.mode -}}
{{- /* 只有灰度区的 gate 知道试验副本：玩家的请求从它这里分过去，服务之间的调用总是走稳定版 */ -}}
{{- $canaries := dict -}}
{{- if and (eq $module "game-gate") (eq (get $svc.env "MMORPG_RELEASE_TRACK") "canary") -}}{{- $canaries = $root.Values.canary | default dict -}}{{- end -}}
- {name: POD_NAME, valueFrom: {fieldRef: {fieldPath: metadata.name}}}
- {name: GAME_POD_NAME, value: $(POD_NAME)}
- {name: GAME_NAMESPACE, value: {{ required "gameNamespace is required" $root.Values.gameNamespace | quote }}}
- {name: GAME_RUN_MODE, value: {{ $root.Values.runMode | quote }}}
- {name: GAME_MANAGEMENT_ADDRESS, value: 0.0.0.0}
- {name: MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED, value: "true"}
# 不就绪时能看到是哪一项、为什么；管理端口只放行给监控
- {name: MANAGEMENT_ENDPOINT_HEALTH_SHOWDETAILS, value: always}
- {name: MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE, value: "health,prometheus,info"}
- {name: JDK_JAVA_OPTIONS, value: {{ include "game-lib.javaOptions" $svc | quote }}}
{{- with $svc.podNamespaceVar }}
- {name: {{ . }}, valueFrom: {fieldRef: {fieldPath: metadata.namespace}}}
{{- end }}
{{- if $svc.zonal }}
- {name: GAME_ZONE_ID, value: {{ printf "%d" (int64 $root.Values.zoneId) | quote }}}
- {name: GAME_DEPLOYMENT_BUILD_ID, value: {{ regexFind "[^:/]+$" (include "game-lib.image" .) | quote }}}
- {name: GAME_WORKLOAD_REVISION, valueFrom: {fieldRef: {fieldPath: "metadata.labels['controller-revision-hash']"}}}
{{- end }}
{{- if or $svc.nodePorts (and $svc.clientPort (eq $mode "podIP")) }}
- {name: GAME_ADVERTISE_HOST, valueFrom: {fieldRef: {fieldPath: status.podIP}}}
{{- end }}
{{- if and $svc.clientPort (ne $mode "podIP") }}
{{- if eq $mode "hostIP" }}
- {name: CLIENT_HOST, valueFrom: {fieldRef: {fieldPath: status.hostIP}}}
{{- else }}
- {name: CLIENT_HOST, value: {{ include "game-lib.clientHost" . | quote }}}
{{- end }}
{{- if ne $mode "loadBalancer" }}
- {name: CLIENT_NODE_PORT_BASE, value: {{ int $svc.nodePortBase | quote }}}
{{- end }}
{{- end }}
{{- if $svc.clientPort }}{{- with $root.Values.clientAccess.webSocketBaseUrl }}
- {name: CLIENT_WS_BASE_URL, value: {{ . | quote }}}
{{- end }}{{- end }}
{{- if has "database" $svc.uses }}
- {name: GAME_MYSQL_HOST, value: {{ required "tidb.host is required" $root.Values.tidb.host | quote }}}
- {name: GAME_MYSQL_PORT, value: {{ int $root.Values.tidb.port | quote }}}
- {name: GAME_MYSQL_SSL_MODE, value: {{ $root.Values.tidb.sslMode | quote }}}
- {name: MMORPG_SQL_DEPLOYMENT_ID, valueFrom: {fieldRef: {fieldPath: metadata.uid}}}
- {name: MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256, value: {{ required "physicalAuthoritySha256 is required" $root.Values.physicalAuthoritySha256 | quote }}}
- {name: MMORPG_SQL_WRITER_GRANT_FILE, value: /run/sql-writer/grant/private/boot-grant.json}
- {name: MMORPG_SQL_WRITER_CONSUME_DIR, value: /run/sql-writer/consume/private}
{{- end }}
{{- if has "redis" $svc.uses }}
- {name: GAME_REDIS_ADDRESS, value: {{ required "redis.address is required" $root.Values.redis.address | quote }}}
{{- end }}
{{- if has "kafka" $svc.uses }}
- {name: GAME_KAFKA_BOOTSTRAP_SERVERS, value: {{ required "kafka.bootstrapServers is required" $root.Values.kafka.bootstrapServers | quote }}}
{{- end }}
{{- range $variable, $peer := $svc.peers }}
- {name: {{ $variable }}, value: {{ include "game-lib.replicaAddresses" (list $root $peer (hasKey $canaries $peer)) | quote }}}
{{- end }}
{{- range $variable, $peer := $svc.singlePeers }}
- {name: {{ $variable }}, value: {{ printf "tri://%s:%d" $peer (int (include "game-lib.stableService" (list $root $peer) | fromYaml).rpcPort) | quote }}}
{{- end }}
{{- range $variable, $peer := $svc.httpPeers }}
- {name: {{ $variable }}, value: {{ printf "http://%s:%d" $peer (int (include "game-lib.stableService" (list $root $peer) | fromYaml).httpPort) | quote }}}
{{- end }}
{{- range $variable, $peer := $svc.hostPeers }}
- {name: {{ $variable }}, value: {{ $peer | quote }}}
{{- end }}
{{- range $variable, $value := omit $svc.env "JDK_JAVA_OPTIONS" }}
- {name: {{ $variable }}, value: {{ $value | quote }}}
{{- end }}
{{- range $secret := $svc.secrets }}
- name: {{ trimSuffix "?" $secret }}
  valueFrom: {secretKeyRef: {name: game-secrets, key: {{ trimSuffix "?" $secret }}{{ if hasSuffix "?" $secret }}, optional: true{{ end }}}}
{{- end }}
{{- end -}}

{{- /*
堆与堆外内存都给死上限，加起来放得进容器。不给的话堆外能涨到与堆一样大，超出容器上限时系统杀的是整个进程，gate 上的人全部掉线。
堆外占八分之一；gate 与 battle 占三分之一，因为每条客户端连接的发送缓冲都在堆外。320 MiB 留给类元数据、编译出的代码、线程栈和 GC，
这部分不随容器变大。剩下的都给堆。
只写 CPU request 不写 limit 时 JVM 看到的是整台机器的核数，会按它开线程池；这里按 request 告诉它，最少 2。
环境文件里的 JDK_JAVA_OPTIONS 只换掉内存以外的参数。
*/ -}}
{{- define "game-lib.javaOptions" -}}
{{- $limit := trimSuffix "Mi" .memory | int -}}
{{- if hasSuffix "Gi" .memory -}}{{- $limit = mul 1024 (trimSuffix "Gi" .memory | int) -}}{{- end -}}
{{- $direct := div $limit (ternary 3 8 (hasKey . "clientPort")) -}}
{{- $heap := sub (sub $limit $direct) 320 -}}
{{- if lt (int $heap) 128 -}}{{- fail (printf "memory %s leaves the JVM a heap of %d MiB, it needs 128" .memory (int $heap)) -}}{{- end -}}
{{- $cores := 0 -}}
{{- if hasSuffix "m" .cpu -}}
{{- $cores = div (add (trimSuffix "m" .cpu | int) 999) 1000 -}}
{{- else -}}
{{- $cores = int .cpu -}}
{{- end -}}
-Xmx{{ $heap }}m -XX:MaxDirectMemorySize={{ $direct }}m {{ get .env "JDK_JAVA_OPTIONS" | default (printf "-XX:+UseG1GC -XX:+ExitOnOutOfMemoryError -XX:ActiveProcessorCount=%d" (max 2 $cores)) }}
{{- end -}}
