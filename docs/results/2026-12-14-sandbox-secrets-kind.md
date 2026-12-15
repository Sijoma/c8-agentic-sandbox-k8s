# Secrets for code in a sandbox, on kind, 2026-12-14

Can code in a sandbox call an API with a key it never holds? Substrate `v1.0.1`'s egress credential injection, tried with
a real key (an OpenRouter key) on the kind cluster. Design and open decisions: `docs/demo/sandbox-secrets.md`.

| | |
| --- | --- |
| Substrate | `v1.0.1`, Envoy egress gateway, bundled Kubernetes Secrets credential provider (`k8s.io`) |
| Template | `py312-data-v2` (`deploy/templates/py312-data-v2.yaml`): `py312-data` plus the gateway's trust bundle, mounted by Substrate, and `SSL_CERT_FILE` and `REQUESTS_CA_BUNDLE` pointing at it |
| Secret | `c8-sandbox-credentials/openrouter`, key `api-key`, in a namespace that holds only keys meant for sandboxes |
| Grant | `examples/secrets/namespace-policy.yaml`: atespace `c8-poc` may resolve Secrets in `c8-sandbox-credentials` only |
| Policy | `examples/secrets/egress-policy-openrouter.yaml`: `https` to `eu.openrouter.ai` only; `Authorization` replaced with `Bearer ` and the key |
| Probe | `examples/secrets/probe_secrets.py`, run in the sandbox; prints status codes, counts and yes/no only |

## Results

| Check | Result |
| --- | --- |
| Key in the sandbox's environment | No |
| Key in files: workspace, `/run/ate` (the trust bundle), `/tmp`, `/etc` | No |
| Allowed host, `Authorization: placeholder` | HTTP 200, OpenRouter lists the key's 6 models: the gateway injected the key |
| Allowed host, no `Authorization` header | HTTP 401: forwarded unchanged, nothing injected |
| `openrouter.ai` and `example.com`, outside the policy | Refused at DNS: the sandbox's DNS relay answers `NXDOMAIN` for names no rule allows |
| Key in the API's response | No |
| Key in the suspended sandbox's snapshot | No. The snapshot (12 files, 1.9 MB unpacked: memory pages, checkpoint, files) holds no match for the whole key, its prefix `sk-or-v1` or its last 12 characters; control strings from the same session are there (the probe's name 37 times, `eu.openrouter.ai` 30, `placeholder` 70) |

The key exists only in the Secret, in the credential provider and in the gateway's request upstream. Code in the sandbox
used the API with it and could not read, print, store or snapshot it.

## End to end through Camunda (12:00 UTC)

The connector now creates the egress policy from the element's posture (`SPEC.md` 7.2). The kind connectors runtime got
the posture `openrouter` (`CAMUNDA_CONNECTOR_SUBSTRATE_POSTURES`, as in `deploy/kind/camunda-values.yaml`) and
`examples/bpmn/agent-credentials-demo.bpmn` names it on its sandbox task. Instance `2251799813727537`, model
`gpt-oss-120b`, task: list the models the API allows, ask two of them what BPMN is, compare.

- The connector created the sandbox from the posture's template `py312-data-v2` and its egress policy: `https` to
  `eu.openrouter.ai`, `Authorization` replaced with the key (read back with `kubectl ate get egress-policy`).
- The model's code first tried `curl` (not in the image), then Python: `GET /models/user` listed the 6 models,
  `POST /chat/completions` asked `amazon/nova-2-lite-v1` and `openai/gpt-oss-120b`; the answer compared both with their
  token counts. Four tool calls, about 20 seconds.
- The model only knew the host and to send `Authorization: placeholder`. The credential provider logged each
  resolution with the sandbox's name: an audit trail per use.

## Findings

- **The namespace policy is read at start in `v1.0.1`.** After the ConfigMap changed, the provider still refused
  ("atespace not permitted for namespace") until `deploy/k8s-credential-provider` was restarted. `v1.1.0-rc` reloads it
  without a restart.
- **The gateway fails closed.** While the grant was missing: 403. While the provider restarted: 503. Neither time did
  the request leave without the key or with the placeholder.
- **The trust bundle works as documented.** Python's `urllib` trusted the gateway's interception certificate through
  `SSL_CERT_FILE`, with no change to the image.
- **Rules match hostname and port only** in `v1.0.1` (`HttpsRule`: hostnames, ports, effects). An injected key can be
  used on its host for anything it permits: keys must be narrowly scoped.
- **Some APIs refuse Python's default user agent.** OpenRouter's Cloudflare front end answered 403 to `Python-urllib`
  and 200 to an explicit user agent. Not Substrate; the tool description should tell the model to set one.
- **Snapshot storage on kind is reachable only from `ate-api-server` and `atelet` pods** (NetworkPolicy `rustfs`). To
  read the snapshot, a short-lived pod in `ate-system` carried the label `app=ate-api-server`; a pod labelled
  `app=atelet` was adopted and deleted by the `atelet` DaemonSet.
- **Separate the keys for sandboxes.** Granting the atespace namespace `camunda` would have let it resolve every Secret
  there, the connectors runtime's internal ones included; a namespace with only sandbox keys avoids that.
