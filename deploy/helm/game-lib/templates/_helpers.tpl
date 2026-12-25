{{- /* 三份 chart 共用的小工具。入参 (list $ 模块名) 的，$ 是根作用域，模块名如 game-login。 */ -}}

{{- /* 本 release 的全局服务是稳定版还是试验副本：chart game-canary 部署的是 canary，其余是 stable。 */ -}}
{{- define "game-lib.track" -}}
{{- ternary "canary" "stable" (eq .Chart.Name "game-canary") -}}
{{- end -}}

{{- /* 稳定版一个服务的最终配置：缺省 ← 事实表 ← values.serviceDefaults ← values.services.<模块>。env 逐个变量合并，其余字段整个替换。 */ -}}
{{- define "game-lib.stableService" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
{{- $facts := include "game-lib.services" $root | fromYaml -}}
{{- if not (hasKey $facts $module) -}}
{{- fail (printf "%s is not in game-lib/templates/_services.tpl" $module) -}}
{{- end -}}
{{- $svc := include "game-lib.serviceDefaults" $root | fromYaml -}}
{{- $env := dict -}}
{{- $layers := list (get $facts $module) ($root.Values.serviceDefaults | default dict) (get ($root.Values.services | default dict) $module | default dict) -}}
{{- range $layer := $layers -}}
{{- range $key, $value := $layer -}}
{{- if eq $key "env" -}}
{{- range $name, $text := $value -}}{{- $_ := set $env $name $text -}}{{- end -}}
{{- else -}}
{{- $_ := set $svc $key $value -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{- $_ := set $svc "env" $env -}}
{{- if and $svc.autoscale (or $svc.clientPort $svc.nodePorts) -}}
{{- fail (printf "%s holds player sessions, so it is scaled by hand (docs/ops/kubernetes.md)" $module) -}}
{{- end -}}
{{- if and $svc.autoscale (or (lt (int $svc.replicas) 2) (lt (int $svc.maxReplicas) (int $svc.replicas))) -}}
{{- fail (printf "services.%s: autoscaling needs 2 <= replicas <= maxReplicas" $module) -}}
{{- end -}}
{{- toYaml $svc -}}
{{- end -}}

{{- /*
本 release 部署的那一份的配置。试验副本在稳定版上再叠 values.canary.<模块>：缺省 1 个副本，不自动扩缩，没有对外入口；
客户端地址不沿用稳定版的，要自己写。
*/ -}}
{{- define "game-lib.service" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
{{- $svc := include "game-lib.stableService" . | fromYaml -}}
{{- if eq (include "game-lib.track" $root) "canary" -}}
{{- $own := get ($root.Values.canary | default dict) $module | default dict -}}
{{- $svc = omit $svc "clientHost" "clientAddresses" "nodePortBase" "ingress" -}}
{{- $_ := set $svc "replicas" 1 -}}
{{- $_ := set $svc "autoscale" false -}}
{{- range $key, $value := omit $own "env" -}}{{- $_ := set $svc $key $value -}}{{- end -}}
{{- range $name, $text := $own.env -}}{{- $_ := set $svc.env $name $text -}}{{- end -}}
{{- $_ := set $svc.env "MMORPG_RELEASE_TRACK" "canary" -}}
{{- $limit := include "game-lib.replicaLimit" . | int -}}
{{- if and $svc.rpcPort (gt (int $svc.replicas) $limit) -}}
{{- fail (printf "canary.%s.replicas may be %d at most, the upper bound of the stable service" $module $limit) -}}
{{- end -}}
{{- end -}}
{{- toYaml $svc -}}
{{- end -}}

{{- /*
最多会有几个副本：地址表、每副本的 Service、写者槽位都按它。试验副本也按稳定版的上限备好，所以加几个试验副本时 gate 不用重启。
*/ -}}
{{- define "game-lib.replicaLimit" -}}
{{- $svc := include "game-lib.stableService" . | fromYaml -}}
{{- if $svc.autoscale -}}{{- int $svc.maxReplicas -}}{{- else -}}{{- int $svc.replicas -}}{{- end -}}
{{- end -}}

{{- /*
gate / battle 要建几个客户端地址，至少每个副本一个。新副本一起来就会被分到玩家（总挑人最少的那台），而云上的负载均衡要几分钟才通，
所以加副本之前先把 clientAddresses 调大，地址通了再加。
*/ -}}
{{- define "game-lib.clientAddresses" -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{- max (int $svc.replicas) (int ($svc.clientAddresses | default 0)) -}}
{{- end -}}

{{- /* 工作负载名：全局服务就是模块名，按区的是 game-gate-z<区号>，试验副本是 <模块>-canary。 */ -}}
{{- define "game-lib.workloadName" -}}
{{- $root := index . 0 -}}
{{- index . 1 -}}{{- include "game-lib.releaseSuffix" $root -}}
{{- end -}}

{{- /* 本 release 自己的对象名后缀：game-platform 没有，game-zone 是 -z<区号>，game-canary 是 -canary。 */ -}}
{{- define "game-lib.releaseSuffix" -}}
{{- if .Values.zoneId -}}{{- printf "-z%d" (int64 .Values.zoneId) -}}{{- else if eq (include "game-lib.track" .) "canary" -}}-canary{{- end -}}
{{- end -}}

{{- /*
选中一个工作负载的 Pod。稳定版与试验副本是同一个服务，名字标签相同（监控、日志、网络策略都按它认），靠 game/track 分开，稳定版的 Service 才选不到试验副本。
gate 与 scene 的轨道是区文件里的变量，不能进这里：选择器建好就不能改，换一次轨道就得关区重开。
*/ -}}
{{- define "game-lib.selectorLabels" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
app.kubernetes.io/name: {{ $module }}
{{- if (get (include "game-lib.services" $root | fromYaml) $module).zonal }}
game/zone: {{ printf "%d" (int64 $root.Values.zoneId) | quote }}
{{- else }}
game/track: {{ include "game-lib.track" $root }}
{{- end }}
{{- end -}}

{{- define "game-lib.commonLabels" -}}
app.kubernetes.io/part-of: game-java
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{- define "game-lib.labels" -}}
{{ include "game-lib.selectorLabels" . }}
{{ include "game-lib.commonLabels" (index . 0) }}
{{- end -}}

{{- /* 镜像必须写死：digest，或永不重打的 tag。 */ -}}
{{- define "game-lib.image" -}}
{{- $root := index . 0 -}}
{{- $module := index . 1 -}}
{{- $image := get ($root.Values.images | default dict) $module | default "" -}}
{{- if not (regexMatch `^[^\s@]+(@sha256:[0-9a-f]{64}|:[A-Za-z0-9_][A-Za-z0-9._-]*)$` $image) -}}
{{- fail (printf "images.%s must be a full image reference with a digest or a fixed tag" $module) -}}
{{- end -}}
{{- if hasSuffix ":latest" $image -}}{{- fail (printf "images.%s must not be :latest" $module) -}}{{- end -}}
{{- $image -}}
{{- end -}}

{{- /*
被调服务全部副本的地址，写进一个 @DubboReference(url)。(list $ 模块名 要不要带上试验副本)。
试验副本的地址带一个参数，gate 里的选路器（game-api 的 ReleaseTrackAndSubsetRouter）靠它认出来；没起的、撤掉的当作不存在。
*/ -}}
{{- define "game-lib.replicaAddresses" -}}
{{- $module := index . 1 -}}
{{- $port := int (include "game-lib.stableService" . | fromYaml).rpcPort -}}
{{- $ordinals := until (include "game-lib.replicaLimit" . | int) -}}
{{- $addresses := list -}}
{{- range $ordinals -}}{{- $addresses = append $addresses (printf "tri://%s-%d:%d" $module . $port) -}}{{- end -}}
{{- if index . 2 -}}
{{- range $ordinals -}}{{- $addresses = append $addresses (printf "tri://%s-canary-%d:%d?release.track=canary" $module . $port) -}}{{- end -}}
{{- end -}}
{{- join ";" $addresses -}}
{{- end -}}

{{- define "game-lib.podSecurityContext" -}}
runAsNonRoot: true
runAsUser: 10001
runAsGroup: 10001
fsGroup: 10001
seccompProfile: {type: RuntimeDefault}
{{- end -}}

{{- define "game-lib.containerSecurityContext" -}}
readOnlyRootFilesystem: true
allowPrivilegeEscalation: false
capabilities: {drop: [ALL]}
{{- end -}}

{{- /* 全部 Pod 都带的可选设置；定时任务和钩子任务也用。 */ -}}
{{- define "game-lib.podOptions" -}}
{{- with .Values.imagePullSecrets }}
imagePullSecrets:
{{- range . }}
  - name: {{ . }}
{{- end }}
{{- end }}
{{- with .Values.priorityClassName }}
priorityClassName: {{ . }}
{{- end }}
{{- end -}}

{{- /* 镜像里 /app 只读，进程能写的只有这两处（Tomcat 工作目录、Netty 的本地库、Dubbo 的 ~/.dubbo）。 */ -}}
{{- define "game-lib.scratchMounts" -}}
- {name: tmp, mountPath: /tmp}
- {name: home, mountPath: /home/game}
{{- end -}}

{{- define "game-lib.scratchVolumes" -}}
- {name: tmp, emptyDir: {}}
- {name: home, emptyDir: {}}
{{- end -}}
