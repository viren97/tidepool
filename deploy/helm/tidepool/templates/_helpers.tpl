{{- define "tidepool.labels" -}}
app.kubernetes.io/name: tidepool-server
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{- end }}

{{- define "tidepool.selector" -}}
app.kubernetes.io/name: tidepool-server
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}
