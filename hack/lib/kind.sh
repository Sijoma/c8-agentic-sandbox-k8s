#!/usr/bin/env bash
# Shared helpers for the kind scripts: grant a ServiceAccount access to Substrate. Source it; it defines functions
# only. The caller sets KUBECONFIG_FILE and KUBE_CONTEXT.

# kind_k runs kubectl against the kind cluster.
kind_k() { kubectl --kubeconfig "${KUBECONFIG_FILE}" --context "${KUBE_CONTEXT}" "$@"; }

# kind_ate runs kubectl ate against the kind cluster, without its shared-identity warning.
kind_ate() { kubectl ate --kubeconfig "${KUBECONFIG_FILE}" --context "${KUBE_CONTEXT}" "$@" 2> >(grep -v 'no --token-file' >&2); }

# ensure_editor ATESPACE MEMBER: makes MEMBER an editor in the atespace's access policy, creating the policy or
# adding to an existing one without dropping its other bindings.
ensure_editor() {
  local atespace="$1" member="$2" policy updated file
  # `get access-policy` exits 0 and prints a message when there is no policy, so inspect the output.
  policy="$(kind_ate get access-policy -a "${atespace}" -o json 2>/dev/null || true)"
  file="$(mktemp)"
  # No policy: kubectl ate prints nothing to stdout or a message. Test for an object, never for "valid JSON": jq 1.6
  # (the installer image) accepts empty input with -e, jq 1.7 and later do not.
  if ! jq -e 'type == "object"' >/dev/null 2>&1 <<<"${policy:-null}"; then
    jq -n --arg m "${member}" '{metadata: {name: "default"}, bindings: [{role: "editor", members: [$m]}]}' >"${file}"
    kind_ate create access-policy -a "${atespace}" -f "${file}" >/dev/null
    printf '   created the %s access policy with %s\n' "${atespace}" "${member}"
  elif jq -e --arg m "${member}" '[.bindings[]? | select(.role == "editor" or .role == "owner") | .members[]?] |
      index($m) != null' >/dev/null <<<"${policy}"; then
    printf '   %s already grants %s\n' "${atespace}" "${member}"
  else
    updated="$(jq --arg m "${member}" '
      if any(.bindings[]?; .role == "editor")
      then .bindings |= map(if .role == "editor" then .members += [$m] else . end)
      else .bindings += [{role: "editor", members: [$m]}] end' <<<"${policy}")"
    printf '%s\n' "${updated}" >"${file}"
    kind_ate update access-policy -a "${atespace}" -f "${file}" >/dev/null
    printf '   added %s as editor in %s\n' "${member}" "${atespace}"
  fi
  rm -f "${file}"
}

# ensure_router_allows SPIFFE_ID: appends the ID to atenet-router's --ingress-allowed-spiffe-ids. A later
# `ate-setup deploy` resets the flag; pass the IDs in ATE_INGRESS_ALLOWED_SPIFFE_IDS there to keep them.
ensure_router_allows() {
  local id="$1" deployment container index current
  deployment="$(kind_k -n ate-system get deploy atenet-router -o json)"
  container="$(jq '.spec.template.spec.containers | map(.name) | index("atenet-router")' <<<"${deployment}")"
  index="$(jq --argjson c "${container}" '.spec.template.spec.containers[$c].args |
    map(startswith("--ingress-allowed-spiffe-ids=")) | index(true)' <<<"${deployment}")"
  current="$(jq -r --argjson c "${container}" --argjson i "${index}" \
    '.spec.template.spec.containers[$c].args[$i]' <<<"${deployment}" | cut -d= -f2-)"
  if [[ ",${current}," == *",${id},"* ]]; then
    printf '   the router already allows %s\n' "${id}"
    return
  fi
  kind_k -n ate-system patch deploy atenet-router --type=json -p "[{\"op\":\"replace\",
    \"path\":\"/spec/template/spec/containers/${container}/args/${index}\",
    \"value\":\"--ingress-allowed-spiffe-ids=${current},${id}\"}]" >/dev/null
  kind_k -n ate-system rollout status deploy/atenet-router --timeout=180s >/dev/null
  printf '   added %s to the router allow-list\n' "${id}"
}

# push_image DOCKERFILE NAME: builds from the repository root, pushes to the kind registry, prints the digest ref.
push_image() {
  local dockerfile="$1" name="$2" root tag
  root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
  tag="localhost:5001/${name}:$(date +%s)"
  docker build -q -f "${root}/${dockerfile}" -t "${tag}" "${root}" >/dev/null
  docker push -q "${tag}" >/dev/null
  printf 'localhost:5001/%s@%s\n' "${name}" \
    "$(docker buildx imagetools inspect "${tag}" --format '{{json .Manifest.Digest}}' | tr -d '"')"
}
