{{- define "polyopenstack.labels" -}}
app.kubernetes.io/part-of: polyopenstack
app.kubernetes.io/managed-by: polyopenstack
app.kubernetes.io/version: {{ .Values.image.tag | default .Chart.AppVersion | quote }}
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version | replace "+" "_" }}
{{- end -}}

{{/* Labels of one component: include "polyopenstack.componentLabels" (dict "root" $ "name" "api") */}}
{{- define "polyopenstack.componentLabels" -}}
{{ include "polyopenstack.labels" .root }}
{{ include "polyopenstack.selectorLabels" . }}
{{- end -}}

{{- define "polyopenstack.selectorLabels" -}}
app.kubernetes.io/name: polyopenstack-{{ .name }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
{{- end -}}

{{- define "polyopenstack.image" -}}
{{ .root.Values.image.registry }}/{{ .root.Values.image.owner }}/polyopenstack-{{ .name }}:{{ .root.Values.image.tag | default .root.Chart.AppVersion }}
{{- end -}}

{{/* Restricted PodSecurity profile for every container we ship. */}}
{{- define "polyopenstack.containerSecurityContext" -}}
allowPrivilegeEscalation: false
capabilities:
  drop: [ALL]
{{- end -}}

{{- define "polyopenstack.podSecurityContext" -}}
runAsNonRoot: true
seccompProfile:
  type: RuntimeDefault
{{- end -}}
