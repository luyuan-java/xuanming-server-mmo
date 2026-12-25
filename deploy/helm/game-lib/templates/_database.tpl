{{- /*
写库服务的启动授权与发布前的库结构步骤。命令都在 game-data 镜像里：com.game.data.tools.DatabaseDeployCommand。
每个写库工作负载有一份固定的账号名册，一个 Pod 序号占一个槽位；Pod 启动前登记这一代、领一份只能用一次的授权，主容器启动时消费。
*/ -}}

{{- /* 控制账号与槽位账号的名字前缀。 */ -}}
{{- define "game-lib.sqlPrefix" -}}
{{- .Values.sqlAccountPrefix | default .Values.gameNamespace -}}
{{- end -}}

{{- /* 一个工作负载的账号名册，JSON。槽位只加不减：删掉的账号对应的那一代没法收尾。 */ -}}
{{- define "game-lib.roster" -}}
{{- $root := index . 0 -}}
{{- $name := include "game-lib.workloadName" . -}}
{{- $slots := int $root.Values.writerSlots -}}
{{- if gt (include "game-lib.replicaLimit" . | int) $slots -}}
{{- fail (printf "%s may run more replicas than writerSlots (%d); raise writerSlots first" $name $slots) -}}
{{- end -}}
{{- $principals := list -}}
{{- range $slot := until $slots -}}
{{- $user := printf "%s_%s_%d" (include "game-lib.sqlPrefix" $root) (trimPrefix "game-" $name | replace "-" "_") $slot -}}
{{- if gt (len $user) 32 -}}
{{- fail (printf "SQL account %s is longer than 32 characters; set a shorter sqlAccountPrefix" $user) -}}
{{- end -}}
{{- $principals = append $principals (printf "%s@%%" $user) -}}
{{- end -}}
{{- dict "workload" $name "principals" $principals | toJson -}}
{{- end -}}

{{- /* (list $ 模块列表) 里连库的模块，逗号隔开。 */ -}}
{{- define "game-lib.onlyDatabase" -}}
{{- $services := include "game-lib.services" (index . 0) | fromYaml -}}
{{- $default := include "game-lib.serviceDefaults" (index . 0) | fromYaml -}}
{{- $modules := list -}}
{{- range $module := splitList "," (index . 1) -}}
{{- if has "database" ((get $services $module).uses | default $default.uses) -}}{{- $modules = append $modules $module -}}{{- end -}}
{{- end -}}
{{- join "," $modules -}}
{{- end -}}

{{- /*
本 release 给哪些模块备着写库账号，逗号隔开。试验副本不看这次列了谁，能起的全备着：
从列表里去掉的那个服务，它最后一代写者要靠名册才收得了尾。
*/ -}}
{{- define "game-lib.databaseModules" -}}
{{- $modules := ternary "game-lib.canaryModules" "game-lib.scopeModules" (eq (include "game-lib.track" .) "canary") -}}
{{- include "game-lib.onlyDatabase" (list . (include $modules .)) -}}
{{- end -}}

{{- define "game-lib.rosterData" -}}
{{- $root := . -}}
{{- range $module := splitList "," (include "game-lib.databaseModules" .) }}
{{ include "game-lib.workloadName" (list $root $module) }}.json: {{ include "game-lib.roster" (list $root $module) | quote }}
{{- end }}
{{- end -}}

{{- /* 一个离线控制账号的连接参数，(list $ SCHEMA sc)。账号由 DBA 每个环境建一次，权限见 docs/ops/kubernetes.md。 */ -}}
{{- define "game-lib.controlAccount" -}}
{{- $root := index . 0 -}}
{{- $role := index . 1 -}}
{{- $user := printf "%s_%s" (include "game-lib.sqlPrefix" $root) (index . 2) -}}
{{- $tidb := $root.Values.tidb -}}
- {name: MMORPG_SQL_{{ $role }}_JDBC_URL, value: {{ printf "jdbc:mysql://%s:%d/%s?sslMode=%s&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=30000" $tidb.host (int $tidb.port) $root.Values.gameNamespace $tidb.sslMode | quote }}}
- {name: MMORPG_SQL_{{ $role }}_USER, value: {{ $user }}}
- {name: MMORPG_SQL_{{ $role }}_PRINCIPAL, value: {{ printf "%s@%%" $user | quote }}}
- name: MMORPG_SQL_{{ $role }}_PASSWORD
  valueFrom: {secretKeyRef: {name: game-sql-control, key: MMORPG_SQL_{{ $role }}_PASSWORD}}
{{- end -}}

{{- /* 跑 DatabaseDeployCommand 的容器共用的部分，(list $ 参数列表)；调用处接着写 env 与 volumeMounts。 */ -}}
{{- define "game-lib.databaseCommand" -}}
{{- $root := index . 0 -}}
image: {{ include "game-lib.image" (list $root "game-data") }}
imagePullPolicy: IfNotPresent
securityContext: {{- include "game-lib.containerSecurityContext" $root | nindent 2 }}
command: [java, -cp, "/app/app.jar:/app/lib/*", com.game.data.tools.DatabaseDeployCommand]
args: {{ index . 1 | toJson }}
resources: {requests: {cpu: 50m, memory: 384Mi}, limits: {memory: 384Mi}}
{{- end -}}

{{- /* 主容器启动 java 之前：领走登记好的账号；授权已经用过就退出 78，由 game-sql-pod-reaper 换掉整个 Pod。 */ -}}
{{- define "game-lib.takeWriterGrant" -}}
(umask 077; mkdir -p "$MMORPG_SQL_WRITER_CONSUME_DIR")
if ls "$MMORPG_SQL_WRITER_CONSUME_DIR"/*.consumed >/dev/null 2>&1; then
  echo "this pod already used its writer grant; game-sql-pod-reaper replaces the pod" >&2
  exit 78
fi
grant="$(dirname "$MMORPG_SQL_WRITER_GRANT_FILE")"
MMORPG_SQL_WRITER_GRANT_SHA256="$(cat "$MMORPG_SQL_WRITER_GRANT_FILE.sha256")"
SPRING_DATASOURCE_USERNAME="$(cat "$grant/username")"
SPRING_DATASOURCE_PASSWORD="$(cat "$grant/password")"
export MMORPG_SQL_WRITER_GRANT_SHA256 SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD
{{- end -}}

{{- /* 初始化容器：只有它看得到全部槽位口令、登记账号和集群令牌。 */ -}}
{{- define "game-lib.registerWriterSlot" -}}
{{- $root := index . 0 -}}
{{- $name := include "game-lib.workloadName" . -}}
- name: register-writer-slot
  image: {{ include "game-lib.image" (list $root "game-data") }}
  imagePullPolicy: IfNotPresent
  securityContext: {{- include "game-lib.containerSecurityContext" $root | nindent 4 }}
  command: [bash, -ec]
  args:
    - |
      umask 077
      mkdir -p /run/sql-writer/grant/private
      exec java -cp '/app/app.jar:/app/lib/*' com.game.data.tools.DatabaseDeployCommand register-pod-boot \
        --roster /etc/sql-writer/roster/{{ $name }}.json --passwords /etc/sql-writer/passwords/passwords.json \
        --output /run/sql-writer/grant/private
  env:
    - {name: GAME_NAMESPACE, value: {{ $root.Values.gameNamespace | quote }}}
    - {name: POD_NAME, valueFrom: {fieldRef: {fieldPath: metadata.name}}}
    - {name: POD_NAMESPACE, valueFrom: {fieldRef: {fieldPath: metadata.namespace}}}
    - {name: MMORPG_SQL_DEPLOYMENT_ID, valueFrom: {fieldRef: {fieldPath: metadata.uid}}}
    - {name: MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256, value: {{ $root.Values.physicalAuthoritySha256 | quote }}}
    - {name: MMORPG_SQL_LOCK_QUALIFICATION_SHA256, value: {{ $root.Values.lockQualificationSha256 | quote }}}
    {{- include "game-lib.controlAccount" (list $root "OPERATOR" "op") | nindent 4 }}
  resources: {requests: {cpu: 50m, memory: 384Mi}, limits: {memory: 384Mi}}
  volumeMounts:
    {{- include "game-lib.scratchMounts" $root | nindent 4 }}
    - {name: sql-grant, mountPath: /run/sql-writer/grant}
    - {name: sql-roster, mountPath: /etc/sql-writer/roster, readOnly: true}
    - {name: sql-passwords, mountPath: /etc/sql-writer/passwords, readOnly: true}
    - {name: cluster-token, mountPath: /var/run/secrets/kubernetes.io/serviceaccount, readOnly: true}
{{- end -}}

{{- define "game-lib.writerVolumes" -}}
{{- $root := index . 0 -}}
{{- $name := include "game-lib.workloadName" . -}}
- {name: sql-grant, emptyDir: {medium: Memory, sizeLimit: 1Mi}}
- {name: sql-consume, emptyDir: {medium: Memory, sizeLimit: 1Mi}}
- name: sql-roster
  configMap: {name: game-sql-rosters{{ include "game-lib.releaseSuffix" $root }}, items: [{key: {{ $name }}.json, path: {{ $name }}.json}]}
- name: sql-passwords
  secret: {secretName: {{ $name }}-sql-slots, defaultMode: 0440}
- name: cluster-token
  projected:
    defaultMode: 0440
    sources:
      - serviceAccountToken: {path: token, expirationSeconds: 3600}
      - configMap: {name: kube-root-ca.crt, items: [{key: ca.crt, path: ca.crt}]}
{{- end -}}

{{- /* 一个 release 的名册与写者身份。 */ -}}
{{- define "game-lib.writerIdentity" -}}
{{- $suffix := include "game-lib.releaseSuffix" . -}}
apiVersion: v1
kind: ConfigMap
metadata:
  name: game-sql-rosters{{ $suffix }}
  namespace: {{ .Release.Namespace }}
  labels:
    {{- include "game-lib.commonLabels" . | nindent 4 }}
    # game-ops deploy secrets 按它找到名册，给每个槽位生成口令
    game/sql-rosters: "true"
data: {{- include "game-lib.rosterData" . | nindent 2 }}
---
apiVersion: v1
kind: ServiceAccount
metadata:
  name: game-sql-writer{{ $suffix }}
  namespace: {{ .Release.Namespace }}
  labels: {{- include "game-lib.commonLabels" . | nindent 4 }}
  annotations:
    # 每一代写者登记时记下它的 UID，收尾时核对；关区删掉再重建，旧的那几代就永远对不上了
    helm.sh/resource-policy: keep
automountServiceAccountToken: false
{{- end -}}

{{- /*
发布前的库步骤，做成 Helm 钩子：任何一步失败，升级就停在这里，不会换任何一个 Pod。
game-platform：空库建表 → 各服务 --migrate → 建槽位账号并按表授权；game-zone：game-scene --migrate → 授权。
game-canary 与 game-platform 相同，只是账号换成试验副本的：表结构整套先升到新版本，只列了一个服务也一样，它可能要读别的服务新加的表。
都能重跑：已经做过的步骤什么都不改。表结构只加不减，新版本升过之后旧版本照常能用。
*/ -}}
{{- define "game-lib.databaseHook" -}}
{{- $root := . -}}
{{- $suffix := include "game-lib.releaseSuffix" . -}}
{{- $modules := splitList "," (include "game-lib.databaseModules" .) -}}
{{- $limits := list -}}
{{- range $module := $modules -}}
{{- $limits = append $limits (printf "%s=%s" (include "game-lib.workloadName" (list $root $module)) (include "game-lib.replicaLimit" (list $root $module))) -}}
{{- end -}}
apiVersion: v1
kind: ConfigMap
metadata:
  # 钩子先于其他对象执行，用不到上面那份名册，自己带一份
  name: game-database-rosters{{ $suffix }}
  namespace: {{ .Release.Namespace }}
  labels: {{- include "game-lib.commonLabels" . | nindent 4 }}
  annotations:
    helm.sh/hook: pre-install,pre-upgrade
    helm.sh/hook-weight: "-1"
    helm.sh/hook-delete-policy: before-hook-creation
data: {{- include "game-lib.rosterData" . | nindent 2 }}
---
apiVersion: batch/v1
kind: Job
metadata:
  name: game-database{{ $suffix }}
  namespace: {{ .Release.Namespace }}
  labels: {{- include "game-lib.commonLabels" . | nindent 4 }}
  annotations:
    helm.sh/hook: pre-install,pre-upgrade
    helm.sh/hook-delete-policy: before-hook-creation
spec:
  backoffLimit: 4
  podFailurePolicy:
    rules:
      - action: Ignore
        onPodConditions: [{type: DisruptionTarget, status: "True"}]
      # 2 = 参数或输入不对，4 = 表结构差异要人来处理；重试没用
      - action: FailJob
        onExitCodes: {operator: In, values: [2, 4]}
  template:
    metadata:
      labels:
        app.kubernetes.io/name: game-database
        {{- include "game-lib.commonLabels" . | nindent 8 }}
    spec:
      restartPolicy: Never
      enableServiceLinks: false
      automountServiceAccountToken: false
      securityContext: {{- include "game-lib.podSecurityContext" . | nindent 8 }}
      {{- include "game-lib.podOptions" . | nindent 6 }}
      initContainers:
        {{- if not .Values.zoneId }}
        - name: prepare-database
          {{- include "game-lib.databaseCommand" (list $root (list "prepare-database")) | nindent 10 }}
          env:
            - {name: GAME_NAMESPACE, value: {{ .Values.gameNamespace | quote }}}
            - {name: MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256, value: {{ .Values.physicalAuthoritySha256 | quote }}}
            - {name: MMORPG_SQL_LOCK_QUALIFICATION_SHA256, value: {{ .Values.lockQualificationSha256 | quote }}}
            {{- include "game-lib.controlAccount" (list $root "SCHEMA" "sc") | nindent 12 }}
          volumeMounts: {{- include "game-lib.scratchMounts" . | nindent 12 }}
        {{- end }}
        {{- range $module := splitList "," (include "game-lib.onlyDatabase" (list . (include "game-lib.scopeModules" .))) }}
        - name: migrate-{{ $module }}
          image: {{ include "game-lib.image" (list $root $module) }}
          imagePullPolicy: IfNotPresent
          securityContext: {{- include "game-lib.containerSecurityContext" $root | nindent 12 }}
          args: [--migrate]
          env:
            - {name: GAME_NAMESPACE, value: {{ $root.Values.gameNamespace | quote }}}
            {{- include "game-lib.controlAccount" (list $root "SCHEMA" "sc") | nindent 12 }}
          resources: {requests: {cpu: 50m, memory: 384Mi}, limits: {memory: 384Mi}}
          volumeMounts: {{- include "game-lib.scratchMounts" $root | nindent 12 }}
        {{- end }}
      containers:
        - name: grant-tables
          {{- include "game-lib.databaseCommand" (list $root (list "grant-tables" "--rosters" "/etc/sql-writer/rosters" "--passwords" "/etc/sql-writer/passwords" "--max-replicas" (join "," $limits))) | nindent 10 }}
          env:
            - {name: GAME_NAMESPACE, value: {{ .Values.gameNamespace | quote }}}
            - {name: MMORPG_SQL_OPERATOR_PRINCIPAL, value: {{ printf "%s_op@%%" (include "game-lib.sqlPrefix" .) | quote }}}
            - {name: MMORPG_SQL_MAINTENANCE_PRINCIPAL, value: {{ printf "%s_maint@%%" (include "game-lib.sqlPrefix" .) | quote }}}
            - {name: MMORPG_SQL_REPAIR_PRINCIPAL, value: {{ printf "%s_repair@%%" (include "game-lib.sqlPrefix" .) | quote }}}
            {{- include "game-lib.controlAccount" (list $root "GRANTER" "gr") | nindent 12 }}
          volumeMounts:
            {{- include "game-lib.scratchMounts" . | nindent 12 }}
            - {name: rosters, mountPath: /etc/sql-writer/rosters, readOnly: true}
            - {name: passwords, mountPath: /etc/sql-writer/passwords, readOnly: true}
      volumes:
        {{- include "game-lib.scratchVolumes" . | nindent 8 }}
        - name: rosters
          configMap: {name: game-database-rosters{{ $suffix }}}
        - name: passwords
          projected:
            defaultMode: 0440
            sources:
              {{- range $module := $modules }}
              {{- $name := include "game-lib.workloadName" (list $root $module) }}
              - secret: {name: {{ $name }}-sql-slots, items: [{key: passwords.json, path: {{ $name }}.json}]}
              {{- end }}
{{- end -}}

{{- /* 缩容缩掉的槽位：Pod 确实没了之后，结束它最后登记的那一代。每 5 分钟对账一次，一个 release 一份。 */ -}}
{{- define "game-lib.slotRetirer" -}}
{{- $root := . -}}
{{- $suffix := include "game-lib.releaseSuffix" . -}}
{{- $name := printf "game-sql-slot-retirer%s" $suffix -}}
{{- $workloads := list -}}
{{- range $module := splitList "," (include "game-lib.databaseModules" .) -}}
{{- $workloads = append $workloads (include "game-lib.workloadName" (list $root $module)) -}}
{{- end -}}
{{ include "game-lib.jobAccount" (list . $name) }}
rules:
  - {apiGroups: [apps], resources: [statefulsets], resourceNames: {{ $workloads | toJson }}, verbs: [get]}
  - {apiGroups: [""], resources: [pods], verbs: [get]}
  - {apiGroups: [""], resources: [serviceaccounts], resourceNames: [game-sql-writer{{ $suffix }}], verbs: [get]}
---
apiVersion: batch/v1
kind: CronJob
metadata:
  name: {{ $name }}
  namespace: {{ .Release.Namespace }}
  labels: {{- include "game-lib.commonLabels" . | nindent 4 }}
spec:
  schedule: "*/5 * * * *"
  startingDeadlineSeconds: 120
  concurrencyPolicy: Forbid
  successfulJobsHistoryLimit: 1
  failedJobsHistoryLimit: 3
  jobTemplate:
    spec:
      backoffLimit: 0
      activeDeadlineSeconds: 240
      ttlSecondsAfterFinished: 86400
      template:
        {{- include "game-lib.jobPod" (list . $name) | nindent 8 }}
          containers:
            - name: retire
              {{- include "game-lib.databaseCommand" (list . (list "retire-removed-slots" "--rosters" "/etc/sql-writer/rosters")) | nindent 14 }}
              env:
                - {name: GAME_NAMESPACE, value: {{ .Values.gameNamespace | quote }}}
                - {name: POD_NAMESPACE, valueFrom: {fieldRef: {fieldPath: metadata.namespace}}}
                - {name: MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256, value: {{ .Values.physicalAuthoritySha256 | quote }}}
                {{- include "game-lib.controlAccount" (list . "OPERATOR" "op") | nindent 16 }}
              volumeMounts:
                {{- include "game-lib.scratchMounts" . | nindent 16 }}
                - {name: rosters, mountPath: /etc/sql-writer/rosters, readOnly: true}
          volumes:
            {{- include "game-lib.scratchVolumes" . | nindent 12 }}
            - name: rosters
              configMap: {name: game-sql-rosters{{ $suffix }}}
{{- end -}}

{{- /*
授权只能用一次，主容器只要重启过（崩溃、内存超限、存活探针失败），原来的 Pod 就再也起不来，只能删掉让 StatefulSet 按同一序号重建。
没有它，每崩一次就少一个副本。整个 namespace 一份，在 game-platform 里。
*/ -}}
{{- define "game-lib.podReaper" -}}
{{- $name := "game-sql-pod-reaper" -}}
{{ include "game-lib.jobAccount" (list . $name) }}
rules:
  - {apiGroups: [""], resources: [pods], verbs: [list, delete]}
---
apiVersion: batch/v1
kind: CronJob
metadata:
  name: {{ $name }}
  namespace: {{ .Release.Namespace }}
  labels: {{- include "game-lib.commonLabels" . | nindent 4 }}
spec:
  schedule: "* * * * *"
  startingDeadlineSeconds: 30
  concurrencyPolicy: Forbid
  successfulJobsHistoryLimit: 1
  failedJobsHistoryLimit: 3
  jobTemplate:
    spec:
      backoffLimit: 0
      activeDeadlineSeconds: 50
      template:
        {{- include "game-lib.jobPod" (list . $name) | nindent 8 }}
          containers:
            - name: replace
              {{- include "game-lib.databaseCommand" (list . (list "replace-consumed-pods")) | nindent 14 }}
              env:
                - {name: POD_NAMESPACE, valueFrom: {fieldRef: {fieldPath: metadata.namespace}}}
              volumeMounts: {{- include "game-lib.scratchMounts" . | nindent 16 }}
          volumes: {{- include "game-lib.scratchVolumes" . | nindent 12 }}
{{- end -}}

{{- /* 定时任务自己的 ServiceAccount、RoleBinding，以及 Role 的开头；调用处接着写 rules。 */ -}}
{{- define "game-lib.jobAccount" -}}
{{- $root := index . 0 -}}
{{- $name := index . 1 -}}
apiVersion: v1
kind: ServiceAccount
metadata:
  name: {{ $name }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.commonLabels" $root | nindent 4 }}
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: {{ $name }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.commonLabels" $root | nindent 4 }}
roleRef: {apiGroup: rbac.authorization.k8s.io, kind: Role, name: {{ $name }}}
subjects:
  - {kind: ServiceAccount, name: {{ $name }}, namespace: {{ $root.Release.Namespace }}}
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: {{ $name }}
  namespace: {{ $root.Release.Namespace }}
  labels: {{- include "game-lib.commonLabels" $root | nindent 4 }}
{{- end -}}

{{- /* 定时任务的 Pod 开头；调用处接着写 containers 与 volumes。 */ -}}
{{- define "game-lib.jobPod" -}}
{{- $root := index . 0 -}}
{{- $name := index . 1 -}}
metadata:
  labels:
    app.kubernetes.io/name: {{ $name }}
    {{- include "game-lib.commonLabels" $root | nindent 4 }}
spec:
  restartPolicy: Never
  enableServiceLinks: false
  serviceAccountName: {{ $name }}
  securityContext: {{- include "game-lib.podSecurityContext" $root | nindent 4 }}
  {{- include "game-lib.podOptions" $root | nindent 2 }}
{{- end -}}
