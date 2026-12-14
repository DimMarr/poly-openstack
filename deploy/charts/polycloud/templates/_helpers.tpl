{{- define "polycloud.labels" -}}
app.kubernetes.io/part-of: polycloud
app.kubernetes.io/managed-by: polycloud
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version }}
{{- end -}}

{{- define "polycloud.image" -}}
{{ .root.Values.image.registry }}/{{ .root.Values.image.owner }}/polycloud-{{ .name }}:{{ .root.Values.image.tag | default .root.Chart.AppVersion }}
{{- end -}}
