{{- define "nanofaas.controlPlane.image" -}}
{{- $image := .Values.controlPlane.image -}}
{{- if eq .Values.controlPlane.runtime "rust" -}}
{{- $repository := $image.repository | default "" | toString -}}
{{- $tag := $image.tag | default "" | toString -}}
{{- if or (empty (trim $repository)) (empty (trim $tag)) -}}
{{- fail "Rust requires explicit controlPlane.image.repository and controlPlane.image.tag" -}}
{{- end -}}
{{- printf "%s:%s" $repository $tag -}}
{{- else -}}
{{- $repository := $image.repository | default "ghcr.io/miciav/nanofaas/control-plane" -}}
{{- $tag := $image.tag | default (printf "v%s" .Chart.AppVersion) -}}
{{- printf "%v:%v" $repository $tag -}}
{{- end -}}
{{- end -}}

{{- define "nanofaas.controlPlane.runtimeArgs" -}}
{{- if eq .Values.controlPlane.runtime "rust" -}}
args:
  - --listen
  - {{ printf "0.0.0.0:%v" .Values.controlPlane.service.ports.http | quote }}
  - --management-listen
  - {{ printf "0.0.0.0:%v" .Values.controlPlane.service.ports.actuator | quote }}
{{- else -}}
{{- $ioWorkerCount := .Values.controlPlane.jvm.ioWorkerCount | default (include "nanofaas.controlPlane.ioWorkerCount" .) -}}
# A native image never reads JAVA_TOOL_OPTIONS (only the HotSpot launcher does), so the
# event-loop count set there below is also passed as an argument. The native binary
# parses -D from its command line; a JVM image, whose ENTRYPOINT ends in -jar, receives
# it as a non-option program argument that Spring Boot ignores.
args:
  - "-Dreactor.netty.ioWorkerCount={{ $ioWorkerCount }}"
{{- end -}}
{{- end -}}

{{- define "nanofaas.controlPlane.runtimeEnv" -}}
{{- include "nanofaas.controlPlane.capabilityEnv" . | trim }}
{{ if eq .Values.controlPlane.runtime "rust" -}}
{{- include "nanofaas.controlPlane.rustEnv" . -}}
{{- else -}}
{{- include "nanofaas.controlPlane.javaEnv" . -}}
{{- end -}}
{{- end -}}

{{- define "nanofaas.controlPlane.capabilityEnv" -}}
{{- $cp := .Values.controlPlane -}}
{{- $legacy := not (hasKey $cp "modules") -}}
{{- if and $legacy (eq $cp.runtime "rust") -}}
{{- fail "Rust requires controlPlane.modules; use [] for a core artifact" -}}
{{- end -}}
{{- $modules := $cp.modules | default (list) -}}
{{- $strategies := list -}}
{{- if has "async-queue" $modules -}}
{{- $strategies = append $strategies "per-function" -}}
{{- end -}}
{{- if has "sync-queue" $modules -}}
{{- $strategies = append $strategies "shared-queue" -}}
{{- end -}}
{{- $p2p := or $legacy (has "p2p-discovery" $modules) -}}
{{- range $module := $modules -}}
{{- if hasKey $cp.moduleCapabilities $module -}}
{{- $capability := index $cp.moduleCapabilities $module -}}
{{- $p2p = or $p2p $capability.p2pDiscovery -}}
{{- $strategies = concat $strategies ($capability.schedulerStrategies | default (list)) -}}
{{- else if contains "@" $module -}}
{{- fail (printf "controlPlane.moduleCapabilities must describe selected module %q" $module) -}}
{{- end -}}
{{- end -}}
{{- range $module, $_ := $cp.moduleCapabilities -}}
{{- if or (not (contains "@" $module)) (not (has $module $modules)) -}}
{{- fail (printf "controlPlane.moduleCapabilities must reference a selected external module: %q" $module) -}}
{{- end -}}
{{- end -}}
{{- $strategy := $cp.scheduler.strategy -}}
{{- if and (not $legacy) $strategy (not (has $strategy $strategies)) -}}
{{- fail (printf "controlPlane.scheduler.strategy %q is unavailable with the selected modules" $strategy) -}}
{{- end -}}
{{- range $cp.extraEnv -}}
{{- if and (hasPrefix "NANOFAAS_P2P_" .name) (not $p2p) -}}
{{- fail (printf "controlPlane.extraEnv %s requires P2P support" .name) -}}
{{- else if and (not $legacy) (eq .name "NANOFAAS_SCHEDULER_STRATEGY") -}}
{{- fail "configure NANOFAAS_SCHEDULER_STRATEGY through controlPlane.scheduler.strategy" -}}
{{- end -}}
{{- end -}}
{{- if .Values.observability.logs.enabled }}
- name: NANOFAAS_LOG_FORMAT
  value: json
{{- end }}
{{- if $p2p }}
- name: NANOFAAS_P2P_SHAREFUNCTIONS
  value: {{ $cp.p2p.shareFunctions | quote }}
- name: NANOFAAS_P2P_SHAREIMAGES
  value: {{ $cp.p2p.shareImages | quote }}
- name: NANOFAAS_P2P_SHARERESOURCES
  value: {{ $cp.p2p.shareResources | quote }}
{{- end }}
- name: POD_NAMESPACE
  valueFrom:
    fieldRef:
      fieldPath: metadata.namespace
- name: NANOFAAS_REGISTRY_PATH
  value: /var/lib/nanofaas/functions.json
{{- if or $legacy $strategies }}
- name: NANOFAAS_SCHEDULER_STRATEGY
  value: {{ $strategy | quote }}
{{- end }}
{{- end -}}

{{- define "nanofaas.controlPlane.javaEnv" -}}
{{- $ioWorkerCount := .Values.controlPlane.jvm.ioWorkerCount | default (include "nanofaas.controlPlane.ioWorkerCount" .) -}}
- name: SERVER_PORT
  value: {{ .Values.controlPlane.service.ports.http | quote }}
- name: MANAGEMENT_SERVER_PORT
  value: {{ .Values.controlPlane.service.ports.actuator | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_INGRESS_BODY_BYTES
  value: {{ .Values.controlPlane.invocationCapacity.ingressBodyBytes | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_EXECUTIONS_GLOBAL
  value: {{ .Values.controlPlane.invocationCapacity.executionsGlobal | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_EXECUTIONS_PER_FUNCTION
  value: {{ .Values.controlPlane.invocationCapacity.executionsPerFunction | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_CANONICAL_INPUT_BYTES_GLOBAL
  value: {{ .Values.controlPlane.invocationCapacity.canonicalInputBytesGlobal | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_CANONICAL_INPUT_BYTES_PER_FUNCTION
  value: {{ .Values.controlPlane.invocationCapacity.canonicalInputBytesPerFunction | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_WAITERS_GLOBAL
  value: {{ .Values.controlPlane.invocationCapacity.waitersGlobal | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_WAITERS_PER_FUNCTION
  value: {{ .Values.controlPlane.invocationCapacity.waitersPerFunction | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_MAX_INPUT_REFERENCES
  value: {{ .Values.controlPlane.invocationCapacity.maxInputReferences | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_RETAINED_INPUT_MAX_DEPTH
  value: {{ .Values.controlPlane.invocationCapacity.retainedInputMaxDepth | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_RETAINED_INPUT_MAX_CONTAINER_ENTRIES
  value: {{ .Values.controlPlane.invocationCapacity.retainedInputMaxContainerEntries | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_RETAINED_INPUT_MAX_VISITED_NODES
  value: {{ .Values.controlPlane.invocationCapacity.retainedInputMaxVisitedNodes | int64 | quote }}
- name: NANOFAAS_INVOCATION_CAPACITY_RETAINED_INPUT_MAX_BYTES_PER_EXECUTION
  value: {{ .Values.controlPlane.invocationCapacity.retainedInputMaxBytesPerExecution | int64 | quote }}
# JAVA_TOOL_OPTIONS, not the Dockerfile's @jvm.options argfile: the event
# loop count depends on this chart's own CPU limit above, not on the
# image, and the JVM reads this env var itself at launch - no shell
# expansion needed even with the distroless exec-form ENTRYPOINT.
# controlPlane.jvm.ioWorkerCount overrides the auto-derived value when
# set; empty (the default) derives it from resources.limits.cpu.
- name: JAVA_TOOL_OPTIONS
  value: "-Dreactor.netty.ioWorkerCount={{ $ioWorkerCount }}"
{{- end -}}

{{- define "nanofaas.controlPlane.rustEnv" -}}
{{- $cp := .Values.controlPlane -}}
{{- range $cp.extraEnv -}}
{{- if has .name (list "JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS") -}}
{{- fail (printf "controlPlane.extraEnv %s is a Java runtime option" .name) -}}
{{- end -}}
{{- end -}}
{{- range $name, $value := $cp.invocationCapacity }}
- name: NANOFAAS_INVOCATIONCAPACITY_{{ upper $name }}
  value: {{ $value | int64 | quote }}
{{- end }}
{{- end -}}
