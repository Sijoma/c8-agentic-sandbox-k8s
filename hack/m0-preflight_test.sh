#!/usr/bin/env bash
# Offline tests for hack/m0-preflight. A fake kubectl stands in for a cluster.

set -Eeuo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "${tmp}"' EXIT

mkdir -p "${tmp}/bin"
cat >"${tmp}/bin/kubectl" <<'EOF'
#!/usr/bin/env bash
set -Eeuo pipefail
args=" $* "
printf '%s\n' "$*" >>"${FAKE_KUBECTL_LOG}"

case "${args}" in
  *" config get-contexts -o name "*)
    printf 'test-context\n'
    ;;
  *" version -o json "*)
    printf '{"serverVersion":{"major":"1","minor":"%s","gitVersion":"v1.%s.0"}}\n' "${FAKE_MINOR:-35}" "${FAKE_MINOR:-35}"
    ;;
  *" get nodes -o json "*)
    cat <<'JSON'
{"items":[
  {"metadata":{"name":"control","labels":{"cloud.google.com/gke-nodepool":"critical"}},"spec":{"providerID":"gce://project/zone/control"},"status":{"nodeInfo":{"operatingSystem":"linux","architecture":"amd64","osImage":"Container-Optimized OS","kernelVersion":"6.6.0","containerRuntimeVersion":"containerd://2.0.0"}}},
  {"metadata":{"name":"sandbox","labels":{"cloud.google.com/gke-nodepool":"sandbox","camunda.io/sandbox":"true"}},"spec":{"providerID":"gce://project/zone/sandbox","taints":[{"key":"ate.dev/sandboxClass","value":"gvisor","effect":"NoSchedule"}]},"status":{"nodeInfo":{"operatingSystem":"linux","architecture":"amd64","osImage":"Container-Optimized OS","kernelVersion":"6.6.0","containerRuntimeVersion":"containerd://2.0.0"}}}
]}
JSON
    ;;
  *" api-resources --api-group=certificates.k8s.io -o name "*)
    printf 'certificatesigningrequests.certificates.k8s.io\n'
    if [[ "${FAKE_MISSING_POD_CERTIFICATES:-false}" != true ]]; then
      printf 'clustertrustbundles.certificates.k8s.io\npodcertificaterequests.certificates.k8s.io\n'
    fi
    ;;
  *" api-resources --api-group=networking.k8s.io -o name "*)
    printf 'networkpolicies.networking.k8s.io\n'
    ;;
  *" get storageclass -o json "*)
    printf '{"items":[{"metadata":{"name":"standard-rwo","annotations":{"storageclass.kubernetes.io/is-default-class":"true"}}}]}\n'
    ;;
  *" auth can-i "*)
    printf 'yes\n'
    ;;
  *" get namespace ate-system "*)
    exit 1
    ;;
  *" create --dry-run=server -o json -f - "*)
    cat
    ;;
  *)
    printf 'unexpected kubectl call: %s\n' "$*" >&2
    exit 99
    ;;
esac
EOF
chmod +x "${tmp}/bin/kubectl"

run_preflight() {
  PATH="${tmp}/bin:${PATH}" FAKE_KUBECTL_LOG="${tmp}/kubectl.log" "${root}/hack/m0-preflight" --context test-context "$@"
}

assert_contains() {
  local file="$1" expected="$2"
  if ! grep -Fq -- "${expected}" "${file}"; then
    printf 'expected %s to contain: %s\n' "${file}" "${expected}" >&2
    cat "${file}" >&2
    exit 1
  fi
}

: >"${tmp}/kubectl.log"
run_preflight >"${tmp}/success.out"
assert_contains "${tmp}/success.out" "PASS  platform is GKE"
assert_contains "${tmp}/success.out" "PASS  all dedicated sandbox nodes carry ate.dev/sandboxClass=gvisor:NoSchedule"
assert_contains "${tmp}/success.out" "PASS  dry-run preserves projected podCertificate volumes"
assert_contains "${tmp}/success.out" "Summary:"
if grep -Eq '(^| )(apply|delete|patch|replace|label|annotate|config use-context|config set)( |$)' "${tmp}/kubectl.log"; then
  printf 'preflight made a mutating kubectl call:\n' >&2
  cat "${tmp}/kubectl.log" >&2
  exit 1
fi
if grep -F ' create ' "${tmp}/kubectl.log" | grep -Fv ' auth can-i create ' | grep -Fvq -- '--dry-run=server'; then
  printf 'preflight made a create call without server dry-run:\n' >&2
  cat "${tmp}/kubectl.log" >&2
  exit 1
fi

if FAKE_MISSING_POD_CERTIFICATES=true run_preflight >"${tmp}/missing-api.out"; then
  printf 'expected missing PodCertificate APIs to fail\n' >&2
  exit 1
fi
assert_contains "${tmp}/missing-api.out" "FAIL  ClusterTrustBundle API is not served"
assert_contains "${tmp}/missing-api.out" "FAIL  PodCertificateRequest API is not served"

if FAKE_MINOR=34 run_preflight --skip-dry-run >"${tmp}/old.out"; then
  printf 'expected Kubernetes 1.34 to fail\n' >&2
  exit 1
fi
assert_contains "${tmp}/old.out" "FAIL  Kubernetes v1.34.0 is below the Substrate minimum 1.35"

printf 'm0-preflight tests passed\n'
