# M2 conformance: connector against Substrate on kind, 2026-12-13

The connector's protocol core (`SandboxCalls`) with the Substrate adapter (`SubstrateSandboxService`, `GrpcActorApi`,
`RouterSandboxdClient`), run as a Job in the cluster with the credentials the real connector uses. Command:
`hack/m2-conformance --kubeconfig <file> --context kind-kind`. Substrate `v1.0.1`, template `py312-v1`.

Result: **11 of 11 checks pass.**

| Check | Result |
| --- | --- |
| Exec creates a sandbox, runs `python3`, handle `c8-poc/sbx-<32 hex>/<uid>` | Pass |
| `INVALID_REQUEST` calls create no actor | Pass |
| Inputs and outputs; `FILE_NOT_FOUND`, `NOT_A_FILE`, `DOCUMENT_TOO_LARGE`, `INVALID_PATH` per output | Pass |
| Five parallel creates with one request key give one handle | Pass |
| Timeout `PT2S`: `timedOut`, `exitCode: null`, empty output, outputs still read, returns early | Pass |
| Output over 30,000 characters keeps the tail | Pass |
| Symlinks out of the workspace are `INVALID_PATH`, for an input and an output | Pass, after a `sandboxd` fix (below) |
| A file survives a synchronous suspend and a resume through the router | Pass |
| Terminate: `SANDBOX_GONE` by handle and by request key, with the ended handle; terminate is idempotent | Pass |
| Lifetime expiry (5 s lifetime): `SANDBOX_GONE` by handle and by request key | Pass |
| Posture `none`: no application reply from the Kubernetes API or `1.1.1.1` | Pass |

## Findings on the way

| Symptom | Cause | Fix |
| --- | --- | --- |
| gRPC calls time out connecting | `ate-system` admits ate-api clients only from namespaces labelled `ate.dev/api-access: "true"` | Label in `deploy/kind/conformance.yaml` |
| TLS fails: `Algorithm constraints check failed on signature algorithm: Ed25519` | The servicedns CA signs with Ed25519; Netty's OpenSSL engine and the JDK trust manager reject it | gRPC uses the JDK TLS provider; `GrpcTlsTest` reproduces the old failure |
| `PERMISSION_DENIED ... lacks "can_create_actor"` | No access policy; the script's existence check was wrong (`get access-policy` exits 0 when there is none) | Script inspects the policy and adds the binding (`ensure_editor` in `hack/lib/kind.sh`) |
| HTTP 503 from the router after a few checks | `no worker has room for the actor`: nothing suspends idle actors yet, and a 2 GiB worker held one 1 GiB actor | Driver terminates each check's sandboxes; workers 4 GiB. The idle-suspend controller is the real fix |
| Output `etc-link/passwd` returned `/etc/passwd` | Under gVisor, Go's `os.Root` follows a symlinked intermediate directory; it rejects it under runc | `sandboxd` checks every path with its own component walk first; `os.Root` stays as a second layer |
| Rotated client certificate not presented | A resumed TLS session skips the key manager; the JDK resumes for 24 h | Client sessions resumable for at most 5 minutes; `PemTlsTest` covers it |

The symlink issue was a conformance bug, not an escalation: commands run as the same user as `sandboxd` and can read
the same files.

## Cluster changes the run makes

- Namespace `c8-connector` with ServiceAccount `connector`.
- Access policy `default` in atespace `c8-poc`: `editor` for `system:serviceaccount:c8-connector:connector`.
- `spiffe://cluster.local/ns/c8-connector/sa/connector` appended to `atenet-router`'s `--ingress-allowed-spiffe-ids` by
  patching the Deployment. A later `ate-setup deploy` resets it; pass it in `ATE_INGRESS_ALLOWED_SPIFFE_IDS` instead.

Not covered yet: egress postures other than `none`, the Camunda document store, and the connector inside a Camunda
connector runtime (M3).
