{{- /*
同名 Service：有会话的（gate、scene、battle）是 headless，只给 StatefulSet 起 Pod 名用；其余是普通 ClusterIP，
给只收一个地址的调用方、HTTP 调用方和 kubectl port-forward 用。
*/ -}}
{{- define "game-lib.service.main" -}}
{{- $root := index . 0 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
apiVersion: v1
kind: Service
metadata:
  name: {{ include "game-lib.workloadName" . }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.labels" . | nindent 4 }}
spec:
  {{- if or $svc.clientPort $svc.nodePorts }}
  clusterIP: None
  {{- else }}
  type: ClusterIP
  {{- end }}
  selector: {{- include "game-lib.selectorLabels" . | nindent 4 }}
  ports:
    {{- if or $svc.clientPort $svc.nodePorts }}
    - {name: mgmt, port: {{ int $svc.managementPort }}, targetPort: mgmt}
    {{- else }}
    {{- with $svc.httpPort }}
    - {name: http, port: {{ int . }}, targetPort: {{ ternary "mgmt" "http" (eq (int .) (int $svc.managementPort)) }}}
    {{- end }}
    {{- with $svc.rpcPort }}
    - {name: rpc, port: {{ int . }}, targetPort: rpc}
    {{- end }}
    {{- end }}
{{- end -}}

{{- /* 客户端地址里的 {zone} 在这里换掉，{ordinal} 留给入口脚本按 Pod 序号换。 */ -}}
{{- define "game-lib.clientHost" -}}
{{- $root := index . 0 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- $host := $svc.clientHost | default "" -}}
{{- if $root.Values.zoneId -}}{{- $host = replace "{zone}" (printf "%d" (int64 $root.Values.zoneId)) $host -}}{{- end -}}
{{- $host -}}
{{- end -}}

{{- /*
gate / battle 的客户端地址怎么给（docs/porting/ops-release-spec.md §5.5）。令牌绑定具体副本，所以每个副本必须有自己的地址：
  podIP         直接给 Pod IP，只有集群内的机器人连得上
  hostIP        给 Pod 所在节点的 IP，端口 nodePortBase + 序号
  publicHost    给固定的 clientHost，端口同上；外部负载均衡把整段端口转给任意节点
  loadBalancer  每个副本一个负载均衡，clientHost 里带 {ordinal}
*/ -}}
{{- define "game-lib.checkClientAccess" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- $mode := $root.Values.clientAccess.mode -}}
{{- $addresses := include "game-lib.clientAddresses" . | int -}}
{{- $values := printf "%s.%s" (ternary "canary" "services" (eq (include "game-lib.track" $root) "canary")) $module -}}
{{- if and $svc.clientPort (has $mode (list "hostIP" "publicHost")) -}}
{{- $base := int ($svc.nodePortBase | default 0) -}}
{{- if or (lt $base 30000) (gt (add $base $addresses) 32768) -}}
{{- fail (printf "%s.nodePortBase must leave %d ports inside 30000-32767" $values $addresses) -}}
{{- end -}}
{{- end -}}
{{- if and $svc.clientPort (has $mode (list "publicHost" "loadBalancer")) -}}
{{- $host := include "game-lib.clientHost" . -}}
{{- if not $host -}}
{{- fail (printf "%s.clientHost is required when clientAccess.mode is %s" $values $mode) -}}
{{- end -}}
{{- if and (eq $mode "loadBalancer") (gt $addresses 1) (not (contains "{ordinal}" $host)) -}}
{{- fail (printf "%s.clientHost must contain {ordinal}: every replica has its own load balancer" $values) -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- /*
每个副本一个客户端 Service。publishNotReadyAddresses 必须开：正在排空或停机的副本已经不就绪，但手里还有票据的玩家要能连回来。
注解里的 {host} 换成这个副本的客户端地址，给 external-dns 这类自动写域名的组件用。
*/ -}}
{{- define "game-lib.clientServices" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- $mode := $root.Values.clientAccess.mode -}}
{{- $name := include "game-lib.workloadName" . -}}
{{- if ne $mode "podIP" -}}
{{- $host := include "game-lib.clientHost" . -}}
{{- range $ordinal := until (include "game-lib.clientAddresses" . | int) }}
---
apiVersion: v1
kind: Service
metadata:
  name: {{ $name }}-{{ $ordinal }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.labels" (list $root $module) | nindent 4 }}
  {{- with $root.Values.clientAccess.annotations }}
  annotations: {{- toYaml . | replace "{host}" ($host | replace "{ordinal}" (toString $ordinal)) | nindent 4 }}
  {{- end }}
spec:
  type: {{ ternary "LoadBalancer" "NodePort" (eq $mode "loadBalancer") }}
  {{- if eq $mode "loadBalancer" }}{{- with $root.Values.clientAccess.loadBalancerClass }}
  loadBalancerClass: {{ . }}
  {{- end }}{{- end }}
  # publicHost 的流量不一定落在 Pod 所在的节点上，只能 Cluster；其余用 Local，保住玩家的真实 IP（限流按它算）
  externalTrafficPolicy: {{ ternary "Cluster" "Local" (eq $mode "publicHost") }}
  publishNotReadyAddresses: true
  selector:
    {{- include "game-lib.selectorLabels" (list $root $module) | nindent 4 }}
    statefulset.kubernetes.io/pod-name: {{ $name }}-{{ $ordinal }}
  ports:
    - name: client
      port: {{ int $svc.clientPort }}
      targetPort: client
      {{- if ne $mode "loadBalancer" }}
      nodePort: {{ add (int $svc.nodePortBase) $ordinal }}
      {{- end }}
{{- end }}
{{- end -}}
{{- end -}}

{{- /* 节点维护时一次最多赶走一个副本。gate 一个都不许赶：赶走就是断开玩家，要先用 game-ops deploy gate-roll 排空。 */ -}}
{{- define "game-lib.disruptionBudget" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
apiVersion: policy/v1
kind: PodDisruptionBudget
metadata:
  name: {{ include "game-lib.workloadName" . }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.labels" . | nindent 4 }}
spec:
  maxUnavailable: {{ ternary 0 1 (eq $module "game-gate") }}
  selector:
    matchLabels: {{- include "game-lib.selectorLabels" . | nindent 6 }}
{{- end -}}

{{- /*
每个 Dubbo 提供方的每个副本一个固定 IP 的 Service。调用方的 Dubbo 只在建连接时解析一次地址，指向 Pod IP 的话 Pod 一换就连不回来；
只用一个 Service 的话每个调用方只有一条长连接，新扩出来的副本分不到流量。所以每个副本单独给一个，调用方列全部地址自己选。
*/ -}}
{{- define "game-lib.replicaServices" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- $name := include "game-lib.workloadName" . -}}
{{- range $ordinal := until (include "game-lib.replicaLimit" . | int) }}
---
apiVersion: v1
kind: Service
metadata:
  name: {{ $name }}-{{ $ordinal }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.labels" (list $root $module) | nindent 4 }}
spec:
  type: ClusterIP
  selector:
    {{- include "game-lib.selectorLabels" (list $root $module) | nindent 4 }}
    statefulset.kubernetes.io/pod-name: {{ $name }}-{{ $ordinal }}
  ports:
    - {name: rpc, port: {{ int $svc.rpcPort }}, targetPort: rpc}
{{- end }}
{{- end -}}

{{- /* 按 CPU 扩缩。缩得慢一点：缩掉一个副本 = 它的调用方各断一条连接，写者槽位也要收尾一次。 */ -}}
{{- define "game-lib.autoscaler" -}}
{{- $root := index . 0 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- $name := include "game-lib.workloadName" . -}}
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: {{ $name }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.labels" . | nindent 4 }}
spec:
  scaleTargetRef: {apiVersion: apps/v1, kind: StatefulSet, name: {{ $name }}}
  minReplicas: {{ int $svc.replicas }}
  maxReplicas: {{ int $svc.maxReplicas }}
  metrics:
    - type: Resource
      resource: {name: cpu, target: {type: Utilization, averageUtilization: 70}}
  behavior:
    scaleDown:
      stabilizationWindowSeconds: 600
      policies: [{type: Pods, value: 1, periodSeconds: 120}]
{{- end -}}

{{- /* 只转发 publicPath 一段路径，管理接口不会跟着露出去。 */ -}}
{{- define "game-lib.ingress" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- if not $svc.publicPath -}}
{{- fail (printf "services.%s.ingress: this service has no public path" $module) -}}
{{- end -}}
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: {{ $module }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.labels" . | nindent 4 }}
  {{- with $svc.ingress.annotations }}
  annotations: {{- toYaml . | nindent 4 }}
  {{- end }}
spec:
  {{- with $svc.ingress.className }}
  ingressClassName: {{ . }}
  {{- end }}
  {{- with $svc.ingress.tlsSecret }}
  tls:
    - {hosts: [{{ $svc.ingress.host }}], secretName: {{ . }}}
  {{- end }}
  rules:
    - host: {{ $svc.ingress.host }}
      http:
        paths:
          - path: {{ $svc.publicPath }}
            pathType: Prefix
            backend: {service: {name: {{ $module }}, port: {name: http}}}
{{- end -}}

{{- /*
入站网络策略：先对本部署的全部 Pod 默认拒绝，再按 _services.tpl 里写的调用关系逐端口放行；加一条调用关系，这里自动多放一条。
全部放在 game-platform，gate 与 scene 的按名字标签选，一份管所有区。出站不限制。
game-canary 照自己的版本再放一套：策略是叠加的，新版本多出来的调用关系，不等全局服务升级就通。
节点到本机 Pod 的流量（kubelet 探针）和 kubectl port-forward 不受网络策略约束，不用放行。
*/ -}}
{{- define "game-lib.networkPolicies" -}}
{{- $root := . -}}
{{- $suffix := include "game-lib.releaseSuffix" . -}}
{{- $services := include "game-lib.services" . | fromYaml -}}
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: game-default-deny{{ $suffix }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.commonLabels" $root | nindent 4 }}
spec:
  podSelector: {matchLabels: {app.kubernetes.io/part-of: game-java}}
  policyTypes: [Ingress]
{{- range $module, $svc := $services }}
{{- $callers := dict }}
{{- range $caller, $facts := $services }}
{{- range $kind, $port := dict "peers" $svc.rpcPort "singlePeers" $svc.rpcPort "hostPeers" $svc.rpcPort "httpPeers" $svc.httpPort }}
{{- if has $module (values (get $facts $kind | default dict)) }}
{{- $_ := set $callers (int $port | toString) (append (get $callers (int $port | toString) | default list) $caller | uniq) }}
{{- end }}
{{- end }}
{{- with get ($facts.nodePeers | default dict) $module }}
{{- $port := get $svc.nodePorts . | int | toString }}
{{- $_ := set $callers $port (append (get $callers $port | default list) $caller | uniq) }}
{{- end }}
{{- end }}
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: {{ $module }}{{ $suffix }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.commonLabels" $root | nindent 4 }}
spec:
  podSelector: {matchLabels: {app.kubernetes.io/name: {{ $module }}}}
  policyTypes: [Ingress]
  {{- if or $callers $svc.clientPort $svc.publicPath $root.Values.monitoringNamespace }}
  ingress:
    {{- range $port, $names := $callers }}
    - from:
        - podSelector:
            matchExpressions:
              - {key: app.kubernetes.io/name, operator: In, values: [{{ join ", " $names }}]}
      ports: [{port: {{ $port }}, protocol: TCP}]
    {{- end }}
    {{- if $svc.clientPort }}
    # 玩家直连，来源是任意公网地址
    - ports: [{port: {{ int $svc.clientPort }}, protocol: TCP}]
    {{- end }}
    {{- if $svc.publicPath }}
    # Ingress 控制器或负载均衡，来源随环境不同；官方通行证的回调也在集群内直接打网关的这个端口
    - ports: [{port: {{ int $svc.httpPort }}, protocol: TCP}]
    {{- end }}
    {{- with $root.Values.monitoringNamespace }}
    - from: [{namespaceSelector: {matchLabels: {kubernetes.io/metadata.name: {{ . }}}}}]
      ports: [{port: {{ int $svc.managementPort }}, protocol: TCP}]
    {{- end }}
  {{- else }}
  ingress: []
  {{- end }}
{{- end }}
{{- end -}}
