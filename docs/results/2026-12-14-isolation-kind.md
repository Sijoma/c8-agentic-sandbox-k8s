# Isolation checks on kind, 2026-12-14

Can a sandbox reach anything private in the cluster? Two new conformance checks (`Isolation` in
`connector/src/test/.../conformance/`), run with `hack/m2-conformance` on the kind cluster with Substrate `v1.0.1`.
Result: **13 of 13**; no private service answered a sandbox, with posture `none` or with a posture that allows a public
host.

## How the checks work

- Each target is probed with its own protocol (HTTP, TLS then HTTP, or PostgreSQL's SSL request), so an answer means the
  service itself answered. A TCP connect alone proves nothing: the egress gateway accepts connects.
- From the sandbox, each target is probed by name and by the address the runner resolves, so the sandbox's DNS cannot
  hide a reachable address.
- The runner (the conformance pod, outside any sandbox) probes each target first, as the control. A target the runner
  cannot reach either proves nothing and is reported as such; at least one target must answer the runner.
- The second check gives the sandbox a posture that allows `pypi.org:443` (a `tls_passthrough` rule): `pypi.org` must
  answer, private targets still not.

## Results

| Target | Runner | Sandbox, posture `none` | Sandbox, public egress |
| --- | --- | --- | --- |
| Kubernetes API (`kubernetes.default.svc`, and its address) | answers | refused (name), no answer (address) | the same |
| Kubelet of the node (`HOST_IP:10250`) | answers | no answer | no answer |
| Camunda REST and gRPC (`camunda-zeebe-gateway`) | answers | refused, no answer | refused by the gateway |
| Connectors runtime (`camunda-connectors`, holds connector secrets) | answers | refused, no answer | refused by the gateway |
| A private test service (`isolation-target`, agnhost) | answers | refused, no answer | refused by the gateway |
| Substrate API, router, PostgreSQL, snapshot store, credential provider | not reachable (NetworkPolicy) | refused, no answer | refused or refused by the gateway |
| Cloud metadata (`169.254.169.254`, `metadata.google.internal`, `169.254.170.23`, `fd00:ec2::254`) | not present on kind | refused | refused |
| `pypi.org:443` (allowed in the second check) | | | **answers** |

## Findings

- **A sandbox with an egress policy gets refusals from the gateway itself.** Without a policy the gateway closes
  connections; with one it reads each connection as HTTP and answers 403 (`server: envoy`) for a destination no rule
  allows and 400 for bytes that are not HTTP, for example a PostgreSQL request to a private address. The first runs
  counted these as answers; checked by hand, then classified as `DENIED`.
- **A passthrough rule needs SNI.** TLS to `pypi.org` without the server name was dropped, with it `HTTP/1.1 200`.
- **Rules without a key now use `tls_passthrough`** in the connector (no interception, so any template works); rules
  with a key stay `https` and need the trust bundle.
- **Substrate's own components are protected twice:** the gateway refuses them, and `ate-system`'s NetworkPolicies keep
  even the runner out. The check proves the sandbox is refused but cannot tell the two layers apart.
- **Cloud metadata is not proven here:** kind has none. Substrate's worker rejects `169.254.0.0/16` before the gateway
  (Substrate's network egress guide), and the gateway's deny list covers the metadata addresses; a run on a cloud
  cluster confirms it.
