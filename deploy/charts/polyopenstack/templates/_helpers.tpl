{{- define "polyopenstack.labels" -}}
app.kubernetes.io/part-of: polyopenstack
app.kubernetes.io/managed-by: polyopenstack
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version }}
{{- end -}}

{{- define "polyopenstack.image" -}}
{{ .root.Values.image.registry }}/{{ .root.Values.image.owner }}/polyopenstack-{{ .name }}:{{ .root.Values.image.tag | default .root.Chart.AppVersion }}
{{- end -}}
