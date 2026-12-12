{{/* One of our own images: by digest when Kargo has set one, else by tag. */}}
{{- define "nb.image" -}}
{{- $image := index .root.Values.images .name -}}
{{- $repository := $image.repository -}}
{{- if .root.Values.registry }}{{ $repository = printf "%s/%s" .root.Values.registry $repository }}{{ end -}}
{{- if $image.digest -}}
{{ $repository }}@{{ $image.digest }}
{{- else -}}
{{ $repository }}:{{ $image.tag }}
{{- end -}}
{{- end -}}

{{- define "nb.labels" -}}
app.kubernetes.io/name: {{ . }}
app.kubernetes.io/part-of: nordicbank
{{- end -}}

{{- define "nb.selector" -}}
app.kubernetes.io/name: {{ . }}
{{- end -}}

{{/* Argo CD applies the stack in waves, and waits for one to be healthy before the next, like depends_on. */}}
{{- define "nb.wave" -}}
argocd.argoproj.io/sync-wave: {{ . | quote }}
{{- end -}}

{{/*
A component's certificates from certs-init, at /certs as in compose. The files are 0440 and belong to the pod's
fsGroup, so the container's user reads them and nobody else.
*/}}
{{- define "nb.certsVolume" -}}
- name: certs
  secret:
    secretName: certs-{{ . }}
    defaultMode: 0440
{{- end -}}

{{- define "nb.certsMount" -}}
- name: certs
  mountPath: /certs
  readOnly: true
{{- end -}}

{{/*
bao and with-secrets.sh for the containers that get their passwords from OpenBao, what the bao-tools volume
is in compose. An init container copies them from the OpenBao image.
*/}}
{{- define "nb.baoToolsInit" -}}
- name: bao-tools
  image: {{ .Values.thirdParty.openbao }}
  command: ["sh", "-c", "cp /usr/bin/bao /scripts/with-secrets.sh /opt/bao/ && chmod 555 /opt/bao/bao /opt/bao/with-secrets.sh"]
  securityContext:
    allowPrivilegeEscalation: false
  volumeMounts:
    - name: bao-tools
      mountPath: /opt/bao
    - name: openbao-scripts
      mountPath: /scripts
      readOnly: true
{{- end -}}

{{- define "nb.baoToolsVolumes" -}}
- name: bao-tools
  emptyDir: {}
- name: openbao-scripts
  configMap:
    name: openbao-scripts
{{- end -}}

{{- define "nb.baoToolsMount" -}}
- name: bao-tools
  mountPath: /opt/bao
  readOnly: true
{{- end -}}

{{- define "nb.openbaoEnv" -}}
- name: BAO_ADDR
  value: https://openbao:8200
- name: BAO_CACERT
  value: /certs/ca.crt
{{- end -}}

{{/* A Service on the host's port, through k3s's load balancer, like a published port in compose. */}}
{{- /*
LoadBalancer puts the port on the host, through k3s's own load balancer. Only one environment on the node can
have the ports, so the others keep their Services inside the cluster.
*/ -}}
{{- define "nb.serviceType" -}}
{{ if .Values.exposeOnHost }}LoadBalancer{{ else }}ClusterIP{{ end }}
{{- end -}}

{{- define "nb.publicService" -}}
apiVersion: v1
kind: Service
metadata:
  name: {{ .name }}-public
  labels:
    {{- include "nb.labels" .name | nindent 4 }}
spec:
  type: {{ include "nb.serviceType" .root }}
  selector:
    {{- include "nb.selector" .name | nindent 4 }}
  ports:
    - name: public
      port: {{ .port }}
      targetPort: {{ .targetPort }}
{{- end -}}
