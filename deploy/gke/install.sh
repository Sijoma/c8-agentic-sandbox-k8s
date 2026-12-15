#!/usr/bin/env bash
# Installs Agent Substrate and this project's sandbox platform into a GKE cluster that serves the pod-certificate APIs
# and has a sandbox node pool (deploy/gke/sandbox-pool.yaml). Two callers: a workstation (--kubeconfig, --context, and
# a Substrate checkout), and the installer image (images/substrate-installer) as a Job inside the cluster
# (deploy/gke/installer-job.yaml). Idempotent: every step checks or applies, so a rerun (a retried Job) continues where
# another stopped.
#
# Usage: deploy/gke/install.sh (--in-cluster | --kubeconfig PATH --context NAME) --substrate-root PATH
#          [--repo-root PATH] [--images-tag TAG] [--project ID] [--snapshot-bucket NAME --transfer-service-account EMAIL]
#
# The snapshot storage (a GCS bucket, and the service account Substrate mints per-actor tokens for, with its grants)
# must exist; this script creates no cloud resource. It comes from the options, from PROJECT_ID, SNAPSHOT_BUCKET and
# TRANSFER_SERVICE_ACCOUNT, or from a ConfigMap named by INSTALL_CONFIGMAP (namespace/name) with the keys projectId,
# substrateSnapshotBucket and substrateTransferServiceAccount, which a platform can publish; the script waits up to 15
# minutes for that ConfigMap to name the bucket.
#
# Steps: install Substrate with deploy/gke/substrate-install.yaml; create the atespace c8-poc and grant the connector
# and the controller; apply the sandbox WorkerPool, the py312-v1 template and the sandbox controller (images from
# ghcr.io, --images-tag). It touches nothing outside ate-system, c8-sandbox, c8-connector and the cluster-scoped
# objects Substrate installs.

set -Eeuo pipefail

KUBECONFIG_FILE=""
KUBE_CONTEXT=""
in_cluster=false
substrate_root=""
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
images_tag="main"
project="${PROJECT_ID:-}"
bucket="${SNAPSHOT_BUCKET:-}"
transfer="${TRANSFER_SERVICE_ACCOUNT:-}"
configmap="${INSTALL_CONFIGMAP:-}"
while (($#)); do
  case "$1" in
    --in-cluster) in_cluster=true; shift ;;
    --kubeconfig) KUBECONFIG_FILE="$2"; shift 2 ;;
    --context) KUBE_CONTEXT="$2"; shift 2 ;;
    --substrate-root) substrate_root="$2"; shift 2 ;;
    --repo-root) repo_root="$2"; shift 2 ;;
    --images-tag) images_tag="$2"; shift 2 ;;
    --project) project="$2"; shift 2 ;;
    --snapshot-bucket) bucket="$2"; shift 2 ;;
    --transfer-service-account) transfer="$2"; shift 2 ;;
    -h | --help) sed -n '2,20p' "$0"; exit 0 ;;
    *) printf 'error: unknown argument %s\n' "$1" >&2; exit 2 ;;
  esac
done
[[ -n "${substrate_root}" ]] || { printf 'error: --substrate-root is required\n' >&2; exit 2; }
work="$(mktemp -d)"
trap 'rm -rf "${work}"' EXIT

if [[ "${in_cluster}" == true ]]; then
  # A kubeconfig for the pod's own ServiceAccount: ate-setup and kubectl ate read a kubeconfig and a context.
  sa=/var/run/secrets/kubernetes.io/serviceaccount
  KUBECONFIG_FILE="${work}/kubeconfig"
  KUBE_CONTEXT="in-cluster"
  kubectl config --kubeconfig "${KUBECONFIG_FILE}" set-cluster in-cluster --embed-certs \
    --server "https://${KUBERNETES_SERVICE_HOST}:${KUBERNETES_SERVICE_PORT}" --certificate-authority "${sa}/ca.crt" >/dev/null
  kubectl config --kubeconfig "${KUBECONFIG_FILE}" set-credentials installer --token "$(cat "${sa}/token")" >/dev/null
  kubectl config --kubeconfig "${KUBECONFIG_FILE}" set-context in-cluster --cluster in-cluster --user installer >/dev/null
fi
[[ -n "${KUBECONFIG_FILE}" && -n "${KUBE_CONTEXT}" ]] ||
  { printf 'error: --in-cluster, or --kubeconfig and --context, are required\n' >&2; exit 2; }

# shellcheck source=hack/lib/kind.sh
source "${repo_root}/hack/lib/kind.sh" # kind_k and kind_ate take any cluster through KUBECONFIG_FILE and KUBE_CONTEXT.
# shellcheck source=deploy/substrate.env
source "${repo_root}/deploy/substrate.env"
images="ghcr.io/sijoma/c8-agentic-sandbox-k8s"
say() { printf '\n== %s\n' "$*"; }

# pin_digest ghcr.io/OWNER/REPO:TAG prints ghcr.io/OWNER/REPO@sha256:..., read anonymously from the public registry.
pin_digest() {
  local ref="$1" repo tag token digest
  repo="${ref#ghcr.io/}" && repo="${repo%:*}" && tag="${ref##*:}"
  token="$(curl -fsS "https://ghcr.io/token?scope=repository:${repo}:pull" | jq -r .token)"
  digest="$(curl -fsSI -H "Authorization: Bearer ${token}" \
    -H 'Accept: application/vnd.oci.image.index.v1+json,application/vnd.oci.image.manifest.v1+json' \
    -H 'Accept: application/vnd.docker.distribution.manifest.list.v2+json,application/vnd.docker.distribution.manifest.v2+json' \
    "https://ghcr.io/v2/${repo}/manifests/${tag}" | tr -d '\r' | awk -F': ' 'tolower($1) == "docker-content-digest" {print $2}')"
  [[ "${digest}" == sha256:* ]] || { printf 'error: no digest for %s\n' "${ref}" >&2; return 1; }
  printf 'ghcr.io/%s@%s\n' "${repo}" "${digest}"
}

say "Snapshot storage"
if [[ -n "${configmap}" ]]; then
  # A Job can start before the platform has written the ConfigMap: wait for it.
  info="{}"
  for _ in $(seq 1 90); do
    info="$(kind_k -n "${configmap%%/*}" get configmap "${configmap#*/}" -o json 2>/dev/null | jq '.data // {}' || printf '{}')"
    jq -e '.substrateSnapshotBucket' >/dev/null <<<"${info}" && break
    sleep 10
  done
  [[ -n "${project}" ]] || project="$(jq -r '.projectId // empty' <<<"${info}")"
  [[ -n "${bucket}" ]] || bucket="$(jq -r '.substrateSnapshotBucket // empty' <<<"${info}")"
  [[ -n "${transfer}" ]] || transfer="$(jq -r '.substrateTransferServiceAccount // empty' <<<"${info}")"
fi
[[ -n "${project}" && -n "${bucket}" && -n "${transfer}" ]] || {
  printf 'error: no project, snapshot bucket and transfer service account: set them with the options, the variables, or INSTALL_CONFIGMAP\n' >&2
  exit 1
}
printf 'project %s, bucket %s, transfer service account %s\n' "${project}" "${bucket}" "${transfer}"

say "Installing Substrate ${SUBSTRATE_VERSION}"
# shellcheck disable=SC2016 # envsubst takes the variable names literally
KUBE_CONTEXT="${KUBE_CONTEXT}" PROJECT_ID="${project}" SNAPSHOT_BUCKET="${bucket}" TRANSFER_GSA_NAME="${transfer%%@*}" \
  envsubst '${KUBE_CONTEXT} ${PROJECT_ID} ${SNAPSHOT_BUCKET} ${TRANSFER_GSA_NAME}' \
  <"${repo_root}/deploy/gke/substrate-install.yaml" >"${work}/substrate-install.yaml"
# The image carries a built ate-setup; a checkout runs it from source. Either way from the Substrate root, where
# ate-setup finds its manifests.
if command -v ate-setup >/dev/null; then
  setup=(ate-setup)
else
  setup=(go run ./cmd/ate-setup)
fi
(cd "${substrate_root}" && "${setup[@]}" deploy ate-system --config "${work}/substrate-install.yaml" \
  --kubeconfig "${KUBECONFIG_FILE}" --no-dev-env)

say "Atespace and access"
kind_ate get atespace c8-poc >/dev/null 2>&1 || kind_ate create atespace c8-poc >/dev/null
kind_k get namespace c8-connector >/dev/null 2>&1 || kind_k create namespace c8-connector >/dev/null
kind_k label namespace c8-connector ate.dev/api-access=true --overwrite >/dev/null
ensure_editor c8-poc "user:system:serviceaccount:c8-connector:connector"
ensure_editor c8-poc "user:system:serviceaccount:c8-connector:sandbox-controller"

say "Sandbox WorkerPool and the py312-v1 template"
kind_k apply -f "${repo_root}/deploy/gke/sandbox-pool.yaml" >/dev/null
kind_k -n c8-sandbox rollout status deployment -l ate.dev/worker-pool=sandbox --timeout=600s >/dev/null || true
kind_k -n c8-sandbox get pods -o wide
if ! kind_ate get actor-template py312-v1 -a c8-poc >/dev/null 2>&1; then
  # Substrate takes a template image only pinned by digest: changing it would invalidate the snapshots.
  sandbox_image="$(pin_digest "${images}/sandbox-py312:${images_tag}")"
  printf 'sandbox image %s\n' "${sandbox_image}"
  # shellcheck disable=SC2016 # envsubst takes the variable name literally
  SANDBOX_IMAGE="${sandbox_image}" envsubst '${SANDBOX_IMAGE}' \
    <"${repo_root}/deploy/templates/py312-v1.yaml" | kind_ate create actor-template -f - >/dev/null
fi
golden=""
for _ in $(seq 1 60); do
  golden="$(kind_ate get actor-template py312-v1 -a c8-poc -o json 2>/dev/null |
    jq -r '.status.goldenSnapshotStatus.goldenTag.name // empty')"
  [[ -n "${golden}" ]] && break
  sleep 10
done
printf 'golden snapshot: %s\n' "${golden:-NOT READY}"

say "Sandbox controller"
# shellcheck disable=SC2016 # envsubst takes the variable names literally
CONTROLLER_IMAGE="${images}/sandbox-controller:${images_tag}" IDLE_TIMEOUT=30s LIFETIME=168h TOMBSTONE_RETENTION=24h \
  envsubst '${CONTROLLER_IMAGE} ${IDLE_TIMEOUT} ${LIFETIME} ${TOMBSTONE_RETENTION}' \
  <"${repo_root}/deploy/kind/controller.yaml" | kind_k apply -f - >/dev/null
kind_k -n c8-connector rollout status deploy/sandbox-controller --timeout=300s

say "Done"
printf 'Substrate and the sandbox platform run.\n'
