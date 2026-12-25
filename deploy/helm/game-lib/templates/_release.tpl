{{- /* 一个服务的全部对象。 */ -}}
{{- define "game-lib.serviceObjects" -}}
{{- $svc := include "game-lib.service" . | fromYaml -}}
{{ include "game-lib.workload" . }}
---
{{ include "game-lib.service.main" . }}
---
{{ include "game-lib.disruptionBudget" . }}
{{- if $svc.rpcPort }}
{{- include "game-lib.replicaServices" . }}
{{- end }}
{{- if $svc.clientPort }}
{{- include "game-lib.clientServices" . }}
{{- end }}
{{- if $svc.podNamespaceVar }}
---
{{ include "game-lib.podReader" . }}
{{- end }}
{{- if $svc.autoscale }}
---
{{ include "game-lib.autoscaler" . }}
{{- end }}
{{- if $svc.ingress }}
---
{{ include "game-lib.ingress" . }}
{{- end }}
{{- end -}}

{{- /* 按区的或全局的全部模块，逗号隔开：给了 zoneId 是按区的，没给是全局的。 */ -}}
{{- define "game-lib.scopeModules" -}}
{{- $zonal := ne (int64 (.Values.zoneId | default 0)) (int64 0) -}}
{{- $modules := list -}}
{{- range $module, $facts := include "game-lib.services" . | fromYaml -}}
{{- if eq $zonal (default false $facts.zonal) -}}{{- $modules = append $modules $module -}}{{- end -}}
{{- end -}}
{{- join "," $modules -}}
{{- end -}}

{{- /*
能起试验副本的模块，逗号隔开：gate 直接把玩家请求转过去的，加上战斗服（match 按队员所在区的轨道挑）。
别的服务只被服务调用，而服务之间的调用总是走稳定版，起了也分不到请求。
*/ -}}
{{- define "game-lib.canaryModules" -}}
{{- $gate := get (include "game-lib.services" . | fromYaml) "game-gate" -}}
{{- append (values $gate.peers) "game-battle" | sortAlpha | join "," -}}
{{- end -}}

{{- /* 本 release 部署哪些模块，逗号隔开；试验副本只起 values.canary 里列出来的，一个都没列就是空串。 */ -}}
{{- define "game-lib.releaseModules" -}}
{{- $services := include "game-lib.services" . | fromYaml -}}
{{- range $module, $unused := .Values.services -}}
{{- if not (hasKey $services $module) -}}{{- fail (printf "services.%s: there is no such service" $module) -}}{{- end -}}
{{- end -}}
{{- $canaries := splitList "," (include "game-lib.canaryModules" .) -}}
{{- range $module, $unused := .Values.canary -}}
{{- if not (has $module $canaries) -}}{{- fail (printf "canary.%s: only these can run canary replicas: %s" $module (join ", " $canaries)) -}}{{- end -}}
{{- end -}}
{{- if eq (include "game-lib.track" .) "canary" -}}
{{- $listed := list -}}
{{- range $module, $unused := .Values.canary -}}{{- $listed = append $listed $module -}}{{- end -}}
{{- join "," $listed -}}
{{- else -}}
{{- include "game-lib.scopeModules" . -}}
{{- end -}}
{{- end -}}

{{- define "game-lib.releaseObjects" -}}
{{- $root := . -}}
{{- with include "game-lib.releaseModules" . }}
{{- range $module := splitList "," . }}
---
{{ include "game-lib.serviceObjects" (list $root $module) }}
{{- end }}
{{- end }}
{{- end -}}
