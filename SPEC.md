# Substrate sandbox connector: specification

Status: proof of concept, 2026-12-14.

## 1. Purpose

This project builds a sandbox connector for the Camunda AI Agent that runs each agent's sandbox as an actor on
[Agent Substrate](https://github.com/agent-substrate/substrate). It implements the public **sandbox protocol** of the
Camunda connectors repository, so the AI Agent uses it without changes.

The proof of concept targets Self-Managed, with Camunda and Substrate co-located in one Kubernetes cluster: kind for
development, a managed cluster (tested on GKE) for integration. A shared installation, where one operator runs Camunda
and Substrate for several teams, is a possible next step. The connector protocol and implementation do not depend on whether
Camunda and Substrate share a cluster.

### Goals

- A protocol-conformant sandbox connector backed by Substrate.
- Sandboxes that hibernate when idle and resume in under a second, with files intact.
- Default-deny network access with named allow-list postures.
- Measurements that support a hosting decision: resume latency, sandboxes per worker pod, snapshot size.

### Non-goals for the proof of concept

- Hosted operation, metering and billing.
- Changes to the AI Agent or to the sandbox protocol.
- A provider SPI implementation: the protocol is the stable contract.
- Multi-region or multi-cloud deployment.

## 2. Protocol baseline

The connector implements the sandbox protocol as defined in the camunda/connectors repository:

| Item | Value |
| --- | --- |
| Repository | `camunda/connectors` |
| Branch | `agentic-ai/sandbox-protocol-docs` (not merged to `main` on 2026-12-13) |
| Commit | `f8b0a2a` (2026-12-08) |
| Protocol page | `connectors/agentic-ai/docs/architecture/sandbox-protocol.md` |
| Decision record | `connectors/agentic-ai/docs/adr/024-sandbox-protocol-and-lifecycle.md` (Accepted, 2026-12-07) |
| Gateway pattern | `connectors/agentic-ai/docs/architecture/extension-points.md` |

When the protocol lands on `main`, re-pin to that commit and diff it against this section. The protocol page wins over
this spec wherever they disagree.

### 2.1 What the protocol requires of a connector

This summary lists every connector-side rule. Section 6 maps each one to Substrate.

**Element.** The sandbox element carries the extension property `io.camunda.agenticai.gateway.type` = `sandbox`. An
agent has at most one sandbox element. The agent activates it with a `toolCall` variable and reads the result from
`toolCallResult`, as for other gateway tools.

**Operations.** `toolCall.operation` is `exec` or `terminate`. Any other value returns `UNSUPPORTED_OPERATION`.

**`exec` fields.**

| Field | Required | Meaning |
| --- | --- | --- |
| `operation` | yes | `exec` |
| `requestKey` | no | Identifies the sandbox to create within the process instance (5.2); absent or blank is the instance's own sandbox. The AI Agent sends one with every call |
| `handle` | no | Sandbox from an earlier result; without it, the call creates the sandbox under `requestKey` |
| `command` | no | Shell command; blank counts as absent |
| `timeout` | no | ISO 8601 duration; default `PT60S`, maximum `PT4M`, larger values become `PT4M`; blank or `null` counts as absent; unparseable, zero or negative returns `INVALID_REQUEST` |
| `inputs` | no | `[{path, document}]` written before the command; empty counts as absent |
| `outputs` | no | `[path]` read after the command; empty counts as absent |

**Rejected before any sandbox work** (no sandbox is created), each with the exact message from the protocol page:

- No command, no inputs and no outputs: `INVALID_REQUEST`.
- Inputs without a command: `INVALID_REQUEST`.
- Bad `timeout`: `INVALID_REQUEST`.
- An input without `path` or `document`: `INVALID_REQUEST`.

**Order inside one job.**

1. Check the whole call: `INVALID_REQUEST`, input paths, duplicate input paths, input sizes. An error stops the call;
   the result carries the handle the call sent, or `null`.
2. Create the sandbox if the call has no handle.
3. Write the inputs. An input error stops the call before the command runs.
4. Run the command.
5. Read the outputs. A missing output fails only its own entry.

An `ok` result always has a handle.

**Limits** (protocol constants, not configuration):

| Limit | Value |
| --- | --- |
| Command timeout | `PT60S` default, `PT4M` maximum |
| Command output | Last 30,000 characters, stdout and stderr merged |
| Input file | 8 MiB |
| Output file | 8 MiB |

**Timeout behavior.** A command past its timeout is stopped. The result has `timedOut: true`, `exitCode: null`, and an
empty `output`. Requested outputs are still read. `result.timeout` holds the applied duration in normalized ISO 8601
form (60 seconds is `PT1M`). A cut output sets `truncated: true`. If the output cannot be read, the result is `ok` with
an empty `output`, `truncated: true` and `exitCode: null`.

**Result shape.**

```json
{
  "status": "ok",
  "handle": "<handle>",
  "result": {
    "exitCode": 0,
    "output": "42\n",
    "timedOut": false,
    "truncated": false,
    "timeout": "PT1M",
    "outputs": [
      { "path": "report.txt", "document": "<document reference>" },
      { "path": "missing.txt", "error": { "code": "FILE_NOT_FOUND", "message": "File missing.txt not found" } }
    ]
  }
}
```

An error result is `{status: "error", handle, error: {code, message}}` with no `result`. A failure that no code names is
not a result: the connector raises an incident.

**Error codes.**

| Code | When | Level |
| --- | --- | --- |
| `SANDBOX_GONE` | The handle's sandbox has ended, or the sandbox the request key maps to has ended | Call |
| `UNSUPPORTED_OPERATION` | `operation` is not `exec` or `terminate` | Call |
| `INVALID_REQUEST` | See the rejected forms above | Call |
| `INVALID_PATH` | Empty, absolute, or containing a `..` segment | Call for an input, per output for an output |
| `DUPLICATE_PATH` | Two inputs with the same literal path | Call |
| `DOCUMENT_TOO_LARGE` | A file larger than 8 MiB | Call for an input, per output for an output |
| `FILE_NOT_FOUND` | An output path does not exist | Per output |
| `NOT_A_FILE` | An output path is a directory | Per output |

**Lifecycle.**

- Creation is idempotent by request key: retries and parallel calls with the same key and the same creation
  parameters get the same sandbox. The connector MUST send the same creation parameters for every create under one key.
- A sandbox has a fixed lifetime from creation; use does not extend it.
- After the lifetime ends or after `terminate`, a call naming the sandbox, or creating again under its request key,
  returns `SANDBOX_GONE` with the ended sandbox's handle. The connector never creates a sandbox for a handle that is
  gone.
- `terminate` is sent only by a modeled task after the agent ends. It returns `ok` for a gone sandbox and for a call
  without a handle (`handle: null`). The connector never ends a sandbox on its own after a job.

**Connector-specific items the protocol leaves open:** the handle format, how the request key maps to a sandbox, the
session lifetime, and how idle time is handled. Sections 5 and 6 define them for Substrate.

## 3. Architecture

```mermaid
flowchart TB
    subgraph cluster["One Kubernetes cluster"]
        subgraph camunda["Camunda namespace(s)"]
            agent["AI Agent<br/>sandbox_exec tool"]
            conn["Substrate sandbox connector<br/>(this repo: connector/)"]
            agent -- "toolCall / toolCallResult" --> conn
        end
        subgraph substrate["Agent Substrate (ate-system)"]
            api["ate-api-server<br/>gRPC, mTLS"]
            router["atenet-router<br/>HTTP, mTLS"]
            egress["atenet-egress"]
            actor["Sandbox actor on dedicated workers<br/>sandboxd + tools<br/>(this repo: sandboxd/)"]
        end
        subgraph lifecycle["sandbox-system"]
            ctrl["Sandbox controller<br/>(this repo: controller/)"]
        end
        store[("Snapshot storage<br/>S3-compatible")]
    end
    conn -- "Create/Get/Update/Suspend actor" --> api
    conn -- "exec, files (ate-target-actor)" --> router
    ctrl -- "List/Suspend/Delete actor" --> api
    ctrl -- "GET /v1/status" --> router
    router --> actor
    actor -- "outbound" --> egress
    actor -. "snapshots" .-> store
```

| Component | Language | Runs in | Responsibility |
| --- | --- | --- | --- |
| `connector/` | Java 21, Camunda Connector SDK | Connector runtime | Implements the sandbox protocol; maps it to Substrate calls and `sandboxd` requests; moves Camunda documents |
| `sandboxd/` | Go | Inside each sandbox actor | HTTP server that runs commands and reads and writes files under `/workspace` |
| `controller/` | Go, Substrate Go client | Its own Deployment | Suspends idle actors, expires actors past their lifetime, deletes tombstones |
| `images/` | Dockerfiles | Built into sandbox images | Base images: `sandboxd` plus a toolchain (Python first) |
| `deploy/` | YAML | Shared Kubernetes cluster | Substrate installation, WorkerPool, ActorTemplates, atespace setup, controller manifests |

### 3.1 Co-location and isolation

The connector and sandbox controller reach Substrate through cluster-local Services; no cross-cluster network path is
required. Both retain mTLS credentials. Snapshot storage remains required; the proof of concept can run an in-cluster
S3-compatible store. Substrate's pinned installation also requires PostgreSQL and Kubernetes 1.35 or newer.

Namespaces are organizational boundaries, not the sandbox security boundary. On a managed cluster, sandbox worker pods must run on
dedicated sandbox nodes, separate from Camunda and control-plane workloads, using node placement constraints and taints
with narrowly scoped tolerations. A Substrate `WorkerPool` selects actor workers; it is not itself a Kubernetes node
pool. Verify the pinned WorkerPool API's pod placement support before writing manifests. kind can use a reduced local
layout, but does not establish cloud isolation or measurement results.

Actors receive no Camunda credentials, Kubernetes credentials or node credentials. Network controls must prevent actor
access to the Kubernetes API, cloud metadata endpoints, Camunda and other cluster-private services, including when a
named posture permits public egress. Validate this through the actual Substrate dataplane; do not assume ordinary pod
NetworkPolicies alone control actor traffic. Apply worker and actor resource limits to protect Camunda capacity.
Co-location increases the consequences of a sandbox escape; dedicated nodes and namespaces do not establish a
production-grade security boundary or replace a security review and penetration test.

### 3.2 A managed cluster (GKE)

Development runs on kind; integration on GKE (`deploy/gke/`). A cluster needs:

- the `certificates.k8s.io` `podcertificaterequests` and `clustertrustbundles` APIs, which Substrate's pod identities
  need: GA and on by default from Kubernetes 1.37; on 1.35 they are beta, off by default, and GKE enables them with
  `--enable-kubernetes-unstable-apis`;
- a dedicated sandbox node pool (not E2; labelled `camunda.io/sandbox=true`, tainted
  `ate.dev/sandboxClass=gvisor:NoSchedule`), for `deploy/gke/sandbox-pool.yaml`;
- snapshot storage: a GCS bucket, a snapshot transfer service account, and the grants of `ate-system/ate-api-server`
  (Substrate's operator guide).

`deploy/gke/install.sh` installs Substrate `v1.1.0` from its release images with `deploy/gke/substrate-install.yaml`,
then the WorkerPool, template and controller; the installer image runs the same script as a Job in the cluster.

**Findings that shape it:**

- Nodes created before the APIs were enabled cannot mount pod certificates ("not supported in static kubelet mode",
  "unimplemented"); nodes created after can, but only in node pools created after: a pool from before keeps adding
  nodes that cannot. Enable the APIs when the cluster is created.
- Substrate `v1.0.1` runs on GKE 1.35 with the APIs on: M2 conformance 11 of 11, with snapshots in GCS through workload
  identity, and the isolation checks 13 of 13.
- Capacity: Substrate's control plane and PostgreSQL need about 4 CPU (PostgreSQL alone 2) and the sandbox pool up to
  12; count them against node auto-provisioning limits. Rollouts wait for the autoscaler, so the install document sets
  a 10-minute rollout timeout. A node pool created without nodes gets its first only when a pod asks for one.
- Template images must be pinned by digest; the install resolves the tag on ghcr.io.
- EKS is untested: Substrate's manifests are GKE-oriented (section 11).

## 4. Substrate concepts used

| Substrate concept | Use |
| --- | --- |
| `WorkerPool` (CRD) | One pool for sandboxes, labelled `camunda.io/pool: sandbox`, class `gvisor` for the proof of concept |
| `ActorTemplate` (API record) | One per sandbox image, for example `py312-v1`; golden snapshot enabled |
| Atespace | One per Camunda cluster and tenant; the proof of concept uses one, `c8-poc` |
| Actor | One per sandbox |
| `EgressPolicy` | Created at sandbox creation from the named posture; never updated |
| `SuspendActor` with `DURABILITY_MODE_SYNCHRONOUS` | Idle hibernation |
| `UpdateActor` (`worker_selector`) | Tombstone marker, see 5.4 |
| `DeleteActor` | Final removal by the controller |

Substrate facts this design depends on (verified against the Substrate repository, `main` at `251fe26`, 2026-12-13;
latest release `v1.0.1`):

- Actors have no labels. Names are DNS labels (63 characters at most), unique per atespace.
- `CreateActor` registers an actor as `SUSPENDED`; the first request through the router resumes it.
- Substrate has no exec or file API into an actor; it routes HTTP to the actor's port 80.
- Substrate suspends only on an explicit `SuspendActor`; no idle suspend runs by default.
- An actor without an `EgressPolicy` has no outbound access: DNS resolution fails, and TCP connections are accepted
  and then reset before any data arrives (observed on kind with `v1.0.1`). Network tests must check for an application
  reply, not a TCP connect.
- `atenet-router` authenticates clients with mTLS; its response timeout defaults to 5 minutes.

**Implementation baseline.** Substrate `v1.1.0`, commit
`16a64bfcacc70d0c151d3a4be810fe87632f34a5`, recorded in `deploy/substrate.env` (upgraded from M0's `v1.0.1`). Recheck design facts above against
this tag before relying on them in code. The pinned install also depends on `ClusterTrustBundle` and
`PodCertificateRequest`, and its default atelet manifest uses GKE credential-provider host paths.

## 5. Connector-specific definitions

### 5.1 Configuration

Central configuration lives in the connector runtime, not in the BPMN model:

| Property | Example | Meaning |
| --- | --- | --- |
| `camunda.connector.substrate.api.address` | `dns:///api.ate-system.svc:443` | gRPC endpoint; server name `api.ate-system.svc` |
| `camunda.connector.substrate.router.address` | `https://atenet-router.ate-system.svc` | Router HTTPS endpoint (Service port 443); server name `atenet-router.ate-system.svc` |
| `camunda.connector.substrate.tls.*` | file paths | The servicedns trust bundle for both endpoints, the API token file, and the router client credential bundle (below) |
| `camunda.connector.substrate.atespace` | `c8-poc` | Atespace for every sandbox of this runtime |
| `camunda.connector.substrate.lifetime` | `P7D` | Sandbox lifetime from creation |
| `camunda.connector.substrate.postures` | `none` only | Named network postures, JSON: name to `{template, rules: [{hosts, ports, header, prefix, credential}]}` (7.2). `none` is built in |
| `camunda.connector.substrate.templates` | `py312-v1` | Allowed ActorTemplate names |
| `camunda.connector.substrate.maxSandboxes` | none | Sandboxes per Camunda cluster that have not ended; a new one waits beyond it (retry `SANDBOX_LIMIT`, 60 s backoff). Env `CAMUNDA_CONNECTOR_SUBSTRATE_MAX_SANDBOXES` |
| `camunda.connector.substrate.maxRunning` | none | Sandboxes per Camunda cluster running at once; a call that would resume another waits beyond it. Env `CAMUNDA_CONNECTOR_SUBSTRATE_MAX_RUNNING` |

Element configuration (in the element template): the sandbox image (one of the allowed templates) and the posture name.

**Credentials and access** (verified with Substrate `v1.0.1` on kind, `docs/results/2026-12-13-m2-conformance.md`).
The connector runs as its own ServiceAccount, in a namespace labelled `ate.dev/api-access: "true"`, which
`ate-system`'s NetworkPolicy requires of ate-api clients.

| Endpoint | Authentication | Grant |
| --- | --- | --- |
| ate-api (gRPC, TLS) | Bearer token: a projected ServiceAccount token with audience `api.ate-system.svc`, read again on every call. No client certificate. | `editor` in the atespace's access policy |
| atenet-router (HTTPS) | Client certificate from a `podCertificate` projection of the `podidentity.podcert.ate.dev/identity` signer | Its SPIFFE ID in the router's `--ingress-allowed-spiffe-ids` (`ATE_INGRESS_ALLOWED_SPIFFE_IDS`) |

Both serving certificates chain to the `servicedns.podcert.ate.dev/identity` ClusterTrustBundle, signed with Ed25519.
The gRPC client uses the JDK TLS provider, because Netty's OpenSSL engine rejects Ed25519 chains. Client TLS sessions
are resumable for at most 5 minutes, so a rotated pod certificate is presented within that time. Every router request
carries `ate-target-actor: <atespace>/<actorName>`.

**Creation parameters** are the template, the posture and the lifetime. Every create under one request key sends the
same three.

### 5.2 Actor name

```
scopedKey = processInstanceKey + "/" + requestKey            # requestKey "" if absent or blank
key       = lowercaseHex(HMAC-SHA256(nameSecret, UTF-8(scopedKey)))   # scopedKey if there is no secret
actorName = "sbx-" + lowercaseHex(SHA-256(UTF-8(key)))[0:32]
```

36 characters, always a valid DNS label, 128 bits of the hash. The process instance key comes from the job context,
never from a variable; it has only digits and ends at the first `/`, so no request key gives the name of another
instance's sandbox. The same instance and request key always give the same name, which makes creation idempotent; two
instances never share a sandbox. `nameSecret` is `CAMUNDA_CONNECTOR_SUBSTRATE_NAME_SECRET` (at least 32 characters),
which `hack/cluster-slot attach` creates once per slot; without it, as on kind, names are bound to the instance but
computable. A handle (5.3) is not bound: passing it to a called process shares its sandbox on purpose. See
`docs/adr/0010-sandboxes-bound-to-process-instances.md`.

### 5.3 Handle

```
handle = atespace + "/" + actorName + "/" + actorUid
```

The handle is opaque to the agent. The `uid` detects a sandbox that was deleted and created again under the same name:
a handle whose `uid` does not match the current actor is gone.

### 5.4 Gone sandboxes and tombstones

The protocol requires `SANDBOX_GONE` for a create under a used request key after the sandbox ended. Substrate would
otherwise create a fresh, empty actor under the freed name. The connector prevents that with a tombstone:

- **Ending a sandbox** (terminate, or lifetime expiry) sets the actor's `worker_selector` to
  `matchLabels: {camunda.io/tombstone: "true"}`, which no pool matches, then suspends it if it runs. No worker can
  resume it, even through the router.
- **Tombstoned or expired actor** = gone. A create that finds it returns `SANDBOX_GONE` with its handle.
- **Retention.** The controller deletes tombstoned actors after `camunda.connector.substrate.tombstoneRetention`
  (default `P1D`), which also frees their snapshots. A create with the same request key after retention creates a new
  sandbox. Document this window; the agent never reuses a request key after `SANDBOX_GONE`, so only a lost create
  result can hit it.

An actor is **expired** when `now > actor.metadata.create_time + lifetime`. The connector checks this on every call; the
controller enforces it in the background.

### 5.5 Idle hibernation

Hibernation is invisible to the protocol. The controller suspends a `RUNNING` actor whose `sandboxd` reports no
activity for `camunda.connector.substrate.idleTimeout` (default `PT30S`; was `PT2M`, shortened for cost: a running
sandbox reserves its memory on a worker, a suspended one none, and a resume costs about 0.2 s). It uses synchronous durability. The pinned
`SuspendActor` (`v1.0.1`) takes no version guard, so a call that arrives between the status read and the suspend can
have its actor suspended under it; the router then resumes it for the next request (open question in section 11). The
next request through the router resumes the actor.

The controller MUST NOT send any request through the router to a `SUSPENDED` actor; any request resumes it.

## 6. Mapping the protocol to Substrate

### 6.1 `exec`

| Step | Connector action |
| --- | --- |
| 1. Check | All protocol checks run in the connector before any network call: required fields, `timeout`, input path rules, duplicate input paths. Input sizes are checked while downloading each Camunda document (stop at 8 MiB + 1 byte). All inputs are downloaded in this step, before the sandbox exists, so an oversized input creates no sandbox; a call holds its inputs in memory. A fractional-second `timeout` rounds up to whole seconds, the unit `sandboxd` runs with. |
| 2a. With a handle | `GetActor(atespace, name)`. `NOT_FOUND`, `uid` mismatch, tombstone or expired → `SANDBOX_GONE` with the sent handle. |
| 2b. Without a handle | Compute the name. `CreateActor` with the element's template. On `ALREADY_EXISTS`, `GetActor`: tombstone or expired → `SANDBOX_GONE` with that actor's handle; a different template → incident ("creation parameters changed for this request key"); otherwise continue with it. If the posture allows egress, `CreateActorEgressPolicy` (treat `ALREADY_EXISTS` as success). |
| 3. Inputs | For each input: download the document, then `PUT /v1/files?path=<path>` through the router. A `sandboxd` path rejection → `INVALID_PATH`. |
| 4. Command | `POST /v1/exec` with the command and the applied timeout. |
| 5. Outputs | For each path: path rules first (`INVALID_PATH` per entry); `GET /v1/stat?path=`; `404` → `FILE_NOT_FOUND`; directory → `NOT_A_FILE`; size > 8 MiB → `DOCUMENT_TOO_LARGE`; else `GET /v1/files?path=` and create a Camunda document. |
| Result | `ok` with the handle, the command result and the outputs. |

Every router request carries `ate-target-actor: <atespace>/<actorName>`.

**Router and Substrate failures.** A `503` from the router after its parking budget ("no worker has room"), a gRPC
`UNAVAILABLE`, or a timeout is not a protocol result. The connector throws a retryable error so the job retries with
backoff; when retries run out, an incident shows the cause.

**Retries.** A retried job can run the command again in the same sandbox, as the protocol states. The element's job
timeout MUST be longer than `PT4M` plus file transfers; the template sets `PT6M`.

### 6.2 `terminate`

| Case | Result |
| --- | --- |
| No handle | Ends the instance's sandbox under the request key (5.2) as below, `{status: ok, handle}`; `{status: ok, handle: null}` if it has none |
| Handle of a live actor | Tombstone (5.4), suspend if running, then `{status: ok, handle}` |
| Handle of a gone actor | `{status: ok, handle}` |

### 6.3 Element template

| Item | Value |
| --- | --- |
| Template ID | `io.camunda.connectors.agenticai.sandbox.substrate.v1` |
| Task type | `io.camunda:agenticai-sandbox-substrate:1` |
| Extension property | `io.camunda.agenticai.gateway.type` = `sandbox`, in "AI Agent tool" mode only |
| Operations (version 3) | "Run code" and "End the sandbox", each field an input of `data.toolCall` (`requestKey`, optional, empty is the instance's own sandbox; `command` or `code`; `inputs`, `outputs`, `timeout`; to end, `requestKey` or `handle`); "AI Agent tool" for the AI Agent's protocol |
| Tool-mode input | `data.toolCall` = `=toolCall` |
| Network posture | `data.posture`, a posture name; empty is `none` (7.2) |
| Standalone input (version 1) | `data.toolCall` = `={operation: "terminate", handle: agent.context.properties.sandbox.handle}` |
| Result variable | `toolCallResult` in tool mode |
| Job timeout | `PT6M` |
| Retries | `3`, backoff `PT10S` |

The terminate task after an AI Agent Sub-process needs "Include agent context" on, as the protocol states.

Implemented in `connector/element-templates/substrate-sandbox-connector.json` (version 3; versions 1 and 2 under `versioned/`),
valid against the element template JSON schema. Version 2 is a form laid out like Camunda's "Run Code with AWS Bedrock Code
Interpreter": Operation, Code Execution (language: Python and JavaScript code run from a quoted heredoc, or a
shell command; files in, files to retrieve, timeout), Session Settings (sandbox key
or, to end it, handle; sandbox environment: a posture by name, which names the image and the network, chosen from a
list with "the runtime's default" and "other"), Output mapping, Error handling and Retries (with job timeout). Inside an AI Agent
sub-process the command is `fromAi(...)`, which makes the task a tool of the agent. Version 1's "Standalone" mode takes
any `toolCall` expression, which the M3a process uses for `exec` as well. Version 2 sets the job timeout as the task header
`jobTimeout` (default `PT6M`, as Camunda's own templates do on 8.10); without it, the runtime's job worker default
applies, which must then be at least `PT6M`.

## 7. Sandbox image and `sandboxd`

### 7.1 Image contract

- `sandboxd` listens on port 80 and is the container's entrypoint (or runs under a minimal init that reaps children).
- `/workspace` is a `durableDir` volume and the working directory of every command.
- Snapshot fidelity: `MEMORY` (default). Files in `/workspace` survive a fallback to a cold boot; background processes
  do not.
- `wakeupProbe`: `GET /v1/readyz` on port 80.
- Runs as a non-root user; no secrets and no Camunda credentials in the image or environment.

Example ActorTemplate (`deploy/templates/py312-v1.yaml`, created with `kubectl ate create actor-template -f`):

```yaml
metadata:
  atespace: c8-poc
  name: py312-v1
containers:
- name: sandbox
  image: ghcr.io/sijoma/c8-agentic-sandbox-k8s/sandbox-py312@sha256:<digest>
  wakeupProbe:
    httpGet:
      path: /v1/readyz
      port: 80
  volumeMounts:
  - name: workspace
    mountPath: /workspace
volumes:
- name: workspace
  durableDir: {}
workerSelector:
  matchLabels:
    camunda.io/pool: sandbox
resources:
  limits:
    cpuMillicores: 1000
    memoryBytes: 1073741824
```

Check the field names against the Substrate API guide for the pinned version before use.

### 7.2 Network postures

| Posture | Substrate setting |
| --- | --- |
| `none` (default) | No `EgressPolicy` |
| Allow-list, for example `pypi` | `EgressPolicy` named `default` with `https` rules for `pypi.org` and `files.pythonhosted.org` |
| Allow-list with a key, for example `github` | `https` rules whose effect `replaceHeaders` puts a key from the cluster's sandbox credentials into a header; needs a template with the gateway's trust bundle (`docs/demo/sandbox-secrets.md`) |

Implemented (2026-12-14): the connector creates the egress policy from the element's posture right after
`CreateActor`, and again for an existing actor (an existing policy counts as created), before the first command. A
posture may name its own template. Proven end to end on kind: an AI Agent's code called OpenRouter with the key injected
(`docs/results/2026-12-14-sandbox-secrets-kind.md`). Not checked yet: a second element naming another posture under
the same request key gets the first posture's policy, unless their templates differ.

Postures are defined only in central configuration. The element references one by name.

### 7.3 `sandboxd` HTTP API

All bodies are JSON unless stated. Errors return `{"code": "<CODE>", "message": "<text>"}`.

| Method and path | Request | Response |
| --- | --- | --- |
| `GET /v1/readyz` | none | `200` when ready |
| `GET /v1/status` | none | `{"lastActivity": "<RFC 3339>", "busy": <bool>}` |
| `POST /v1/exec` | `{"command": "<shell>", "timeoutSeconds": <1..240>}` | `{"exitCode": <int or null>, "output": "<text>", "timedOut": <bool>, "truncated": <bool>}`; `400 INVALID_REQUEST` for a blank command, a missing or out-of-range timeout, or an unknown field |
| `PUT /v1/files?path=<rel>` | raw bytes, at most 8 MiB | `204`; creates parent directories; replaces the file atomically; `413 DOCUMENT_TOO_LARGE`; `409 NOT_A_FILE` for a directory |
| `GET /v1/stat?path=<rel>` | none | `{"type": "file", "dir" or "other", "size": <bytes>}` or `404 FILE_NOT_FOUND` |
| `GET /v1/files?path=<rel>` | none | raw bytes; `404 FILE_NOT_FOUND`; `409 NOT_A_FILE` for anything but a regular file; `413 DOCUMENT_TOO_LARGE` |

Rules:

- **Paths.** Relative to `/workspace`; reject empty, absolute and `..` paths with `INVALID_PATH`; resolve symlinks and
  reject any path that ends outside `/workspace`.
- **Exec.** Runs `/bin/sh -c <command>` in `/workspace` in its own process group, with stdout and stderr merged into one
  stream. Keeps the last 30,000 characters and sets `truncated` if more were written. On timeout, sends `SIGTERM` to the
  group, then `SIGKILL` after 2 seconds, and returns `timedOut: true`, `exitCode: null`, `output: ""`. A shell killed by
  a signal reports `128 + signal`. A background process that keeps the output open does not hold the request beyond
  one second after the shell exits.
- **Serialization.** One exec at a time; a second exec waits for the first. File operations can run in parallel.
- **Activity.** Every request except `readyz` and `status` updates `lastActivity`; a running exec counts as busy.
- **No outbound calls** of its own, no logging of commands, output, paths or file content.
- **Process reaping.** `sandboxd` does not reap orphaned processes; the image runs it under a minimal init.
- **Connector mapping.** A `stat` type other than `file` maps to `NOT_A_FILE` for an output.

## 8. Controller

Runs every `PT10S` per configured atespace (implemented in `controller/`, verified on kind:
`docs/results/2026-12-13-controller.md`):

1. `ListActors`, following pages.
2. For each `RUNNING`, non-tombstoned actor within its lifetime: `GET /v1/status` through the router; if not busy and
   idle at least `idleTimeout`, `SuspendActor` (synchronous). An answer that is not sandboxd's JSON status, such as a
   router error page, is an error and the actor is left alone. The controller never sends a request to an actor that
   is not `RUNNING`, because any request through the router resumes it.
3. For each actor past its lifetime: tombstone (5.4), then suspend it if it runs. No status request is made.
4. For each tombstoned actor: suspend it if it still runs; delete it once its last update is older than
   `tombstoneRetention`. The tombstone has no timestamp of its own, so the retention counts from the actor's
   `update_time` (the tombstone or a later suspend). `DeleteActor` carries the read uid and version, so an actor that
   changed since the list is left for the next pass.

One failed operation does not stop a pass. The controller holds the atespace editor role and a router client
certificate, with the same credential setup as the connector (5.1), and runs as one replica until it has leader
election. It exposes Prometheus metrics: actors seen and running, suspends, tombstones, deletes, errors by operation,
and pass duration. It logs actor names and counts only.

## 9. Repository layout

```
c8-agentic-sandbox-k8s/
  SPEC.md
  README.md
  connector/            Java connector (Maven), element template under element-templates/, vendored Substrate proto
  sandboxd/             Go server
  controller/           Go controller
  images/py312/         Sandbox images: sandboxd and Python; target data adds pandas, matplotlib and openpyxl
  images/connectors-bundle/   Camunda connectors runtime with this connector
  images/connectors-sandbox/  The plain runtime with only this connector
  images/substrate-installer/ The install as a Job (deploy/gke)
  deploy/
    kind/               Local Substrate installation, WorkerPool, atespace, controller
    gke/                Managed-cluster install (script, installer Job, Substrate config, sandbox WorkerPool)
    substrate.env       Pinned Substrate implementation baseline
    templates/          ActorTemplates
  hack/                 Developer and preflight scripts
  examples/bpmn/        M3a process: protocol calls from modeled tasks, a wait past the idle timeout, terminate
  test/conformance/     Protocol conformance tests (section 10)
  docs/adr/             Decisions taken while building
  docs/results/         Results of live runs on kind
  .github/workflows/    Tests and image publishing
```

Generate the Java gRPC client from `api/ateapi/v1/ateapi.proto` of the pinned Substrate version. The Go components use
the Substrate Go module directly.

## 10. Milestones and acceptance

| Milestone | Status (2026-12-14) |
| --- | --- |
| M0 | Done on kind and on GKE |
| M1 | Done |
| M2 | 11 of 11 conformance checks on kind and on GKE; isolation checks 13 of 13 |
| M3 | M3a done on kind and on GKE, with a Camunda 8.10 cluster. M3b waits for an AI Agent that speaks the protocol |
| M4 | Latency on GKE and density on kind measured; snapshot size after real tasks open |

### M0: Substrate deployment on kind and GKE

- Local Substrate installed with `hack/create-kind-cluster.sh` and `ate-setup deploy` from a Substrate checkout at the
  pinned version; `hack/kind-setup` adds the WorkerPool, atespace and templates.
- `hack/m0-preflight` passes read-only checks for Kubernetes 1.35+, pod-certificate APIs, RBAC, dedicated nodes and
  worker-shaped Pod admission on a GKE cluster.
- `deploy/gke/` installs the same pinned version and dependencies into a GKE cluster; Camunda and Substrate use one
  Kubernetes cluster for integration. Verify the cloud installation flags rather than reusing kind-only flags.
- On GKE, the `gvisor` worker class runs on compatible dedicated sandbox nodes; sandbox workers do not schedule on
  Camunda/control-plane nodes and Camunda workloads do not schedule on sandbox nodes.
- Atespace `c8-poc`, a sandbox WorkerPool and the `py312-v1` template exist; the golden snapshot builds.
- A minimal actor executes a command that writes a file, suspends with synchronous durability, resumes through the
  router, and reads the same file. This smoke test can use a minimal actor before `sandboxd` is implemented in M1.
- Environment access, diagnosis and cleanup are documented; external resources are accounted for.

### M1: `sandboxd`

- Unit tests for every rule in 7.3, including timeout kill, truncation at 30,000 characters and symlink escape.
- Runs as an actor; `curl` through `kubectl ate proxy actor` reaches every endpoint.

### M2: Connector conformance

The conformance suite drives the connector directly with `toolCall` payloads against a live Substrate:

- Each `INVALID_REQUEST` form, with the exact protocol message, and no actor created.
- `UNSUPPORTED_OPERATION`, `INVALID_PATH` (input and output), `DUPLICATE_PATH`, `DOCUMENT_TOO_LARGE` (input and output),
  `FILE_NOT_FOUND`, `NOT_A_FILE`.
- Five parallel creates with one request key return one handle.
- `SANDBOX_GONE` after terminate, by handle and by request key; after lifetime expiry, by both.
- Timeout: `timedOut: true`, `exitCode: null`, empty output, requested outputs still read; `timeout` normalized
  (`PT90S` returns `PT1M30S`, `PT10M` returns `PT4M`).
- Output over 30,000 characters returns the tail with `truncated: true`.
- `terminate` without a handle and on a gone sandbox both return `ok`.
- `none` posture: outbound connection fails. `pypi` posture: `pip download` of one package works; another host fails.
  A connection fails when it gets no application reply; a TCP connect alone proves nothing.
- Both postures deny actor access to the Kubernetes API, cloud metadata endpoints, Camunda and other
  cluster-private services. The isolation checks (`Isolation` in the conformance runner, targets in
  `ISOLATION_TARGETS`) probe each target with its own protocol, by name and by address, from a sandbox with posture
  `none` and from one whose posture allows a public host (`ISOLATION_PUBLIC`, which must answer). The runner probes
  each target first as the control; a target it cannot reach proves nothing and is reported so. A refusal by the egress
  gateway (400 or 403 from `envoy`) is not an answer. Passed on kind, 13 of 13
  (`docs/results/2026-12-14-isolation-kind.md`); cloud metadata needs a run on a cloud cluster.

### M3: End to end in Camunda

No released AI Agent supports the protocol yet, so M3 is split.

**M3a: the connector in Camunda, without the agent loop.** Passes on kind (`docs/results/2026-12-13-m3a-kind.md`);
on GKE it ran with a Camunda 8.10 cluster and a named API client.

- The connector runs in a Camunda connector runtime as an outbound connector, with the element template and the
  Camunda document store, in the same cluster as Substrate.
- A process sends protocol `toolCall` payloads from modeled tasks: an `exec` with a document input and output, a
  second `exec` with the handle, and a terminate task. The documents round-trip through Camunda.
- A process instance waits longer than the idle timeout, the controller suspends the sandbox, and the next call
  finds its files.

**M3b: with the AI Agent.** Blocked on an AI Agent that implements the protocol's agent side.

- Camunda and Substrate run in the same environment, using a connectors build with the pinned sandbox protocol
  support and this connector.
- The example process runs on that Self-Managed cluster: the agent writes a script, runs it, fixes it, reruns it and
  exports a result document; the terminate task ends the sandbox.

### M4: Measurements

| Metric | How |
| --- | --- |
| First-call latency (create + first exec) | p50 and p95 over 100 sandboxes |
| Resume latency after hibernation | p50 and p95 over 100 resumes |
| Sandboxes per worker pod | Highest count with resume p95 under 1 s |
| Snapshot size per sandbox | Median and p95 after a typical agent task |

Managed-cluster measurements use dedicated sandbox workers with recorded node types and worker/actor resource limits. Report kind
results separately; shared cluster load and node auto-provisioning must not silently distort the measurements.

## 11. Open questions

- Router access per atespace (Substrate `v1.0.1`, `docs/security/threat-model.md` steps B1 and B2): the router admits
  any caller on its allow-list and resumes the actor with its own rights; it does not check which atespace the caller
  may use. Two Camunda clusters in one installation (one namespace and atespace each) are separated at `ate-api` (each one's
  ServiceAccounts are editors of their own atespace only), but a slot's runtime could call another slot's sandbox
  through the router if it knew the actor's name. With the slot's name secret (5.2) the name cannot be computed from
  the request key or the process instance, which makes that harder, not impossible. Acceptable for test
  environments; for a shared installation ask upstream for per-atespace authorization at the router, or keep one
  router per tenant.
- Workload identity sameness (GKE docs, "Identity sameness", checked 2026-12-13): IAM identifies a principal by
  namespace and ServiceAccount name across every cluster that shares a workload identity pool, which is one per
  project, or the fleet host project's pool with fleet workload identity. When two clusters in one pool run Substrate,
  each `ate-system/ate-api-server` can mint transfer tokens for, and read, the other's snapshot bucket: a compromise
  of one cluster reaches the snapshots of all. A project per GKE cluster is enough if each cluster uses its own
  project's pool, not a fleet's. For clusters that share a project, grant by ServiceAccount UID
  (`principal://.../kubernetes.serviceaccount.uid/<UID>`) instead of by name: whoever creates the grants creates the
  ServiceAccount first and grants its UID, and updates the grant if it is recreated. A unique namespace per installation
  avoids accidental collisions but is no boundary. Conditional IAM policies are another documented option, not yet
  evaluated. Decide for any shared installation.
- Control plane placement: Substrate's `--cordon-system-infra-components` pins `ate-api-server`, `ate-idp-server`,
  `ate-controller`, `atenet-router`, `atenet-egress`, `podcertificate-controller` and `k8s-credential-provider` to a
  pool labelled and tainted `ate.dev/workloadType=ate-system-infra:NoSchedule`, and PostgreSQL to a one-node pool with
  `ate-postgres`; `atelet` stays on every node. Our sandbox taint already keeps the control plane off sandbox nodes;
  cordoning also keeps it off Camunda nodes, so no compromised node of either kind hosts `ate-api-server` and its
  credentials. Likely the production layout; it needs two more node pools.
- Substrate on EKS: the pod-certificate APIs are GA in Kubernetes 1.37, which EKS offers, so an EKS 1.37 cluster
  serves them. Left: an install profile (S3 with IRSA or Pod Identity, the kubelet
  credential-provider host paths, GKE-only settings), gVisor workers on EKS nodes (Auto Mode unverified), and a live test.
  On S3, `atelet` transfers with the pod's own credentials instead of a scoped exchange, so a node escape reaches every
  tenant's snapshots, to read or to overwrite (Substrate threat model T-23, T-24, T-36); upstream #4126 proposes STS
  session policies, #3998 snapshot encryption.
- Runtime compatibility: can Substrate's pinned `gvisor` worker class run on EKS Auto Mode nodes with the required
  privileges and host access? On GKE it runs on standard node pools.
- Dedicated-worker placement: which pinned WorkerPool fields configure node selection, affinity and tolerations?
- Co-location security: answered for network access on kind (the egress gateway refuses every private destination,
  also with public egress allowed; `docs/results/2026-12-14-isolation-kind.md`); cloud metadata to be confirmed on a
  cloud cluster. Open: the residual escape risk (gVisor, the node), for a penetration test.
- Connector runtime deployment: the runtime needs a ServiceAccount token and a pod certificate mounted; a runtime
  that the operator of the Camunda cluster deploys must allow those volumes, or a separate runtime runs beside it.
- Suspend race: `SuspendActor` has no version guard in `v1.0.1`. Can a suspend interrupt a running `exec` that started
  after the controller read `/v1/status`, and if so, does the router retry it or does the job fail and retry? Ask the
  Substrate maintainers for a guarded suspend, or have `sandboxd` refuse new work while a suspend is pending.
- Router authorization: which clients may target which atespace through `atenet-router`? Confirm before sharing one
  router across Camunda clusters.
- Tombstone by `worker_selector`: confirm with the Substrate maintainers that a non-matching selector reliably blocks
  resume, or adopt a supported mechanism.
- The protocol fixes a lifetime and expects a modeled terminate task. Should a Substrate-backed sandbox instead live as
  long as its process instance, and should the protocol allow that?
- Process-end cleanup: without actor labels, the controller cannot map a sandbox to its process instance. Is lifetime
  plus terminate enough for a hosted offering?
- Does Substrate plan to wire its worker-side idle suspend (`RequestActorSuspend`)? It would replace step 2 of the
  controller.
- Secrets for sandbox code: Substrate injects credentials at its egress gateway (`replaceHeaders` with an
  `ate-secret://` URI), so code in a sandbox can call an API without holding its key. Where a Camunda cluster's
  connector secrets are already synced into a Kubernetes Secret in the same cluster, Substrate's `k8s.io` provider can
  name them as `ate-secret://k8s.io/default/<namespace>/<secret>/<key>`, with one atespace per Camunda cluster granted
  only its namespace. Proven on kind with a real key (`docs/results/2026-12-14-sandbox-secrets-kind.md`): the key was
  in no environment, file, response or snapshot of the sandbox. Proposal and open decisions in
  `docs/demo/sandbox-secrets.md`: keys for sandboxes kept apart from connector secrets (the provider grants whole
  namespaces), postures defined by administrators, rules limited to host and port in `v1.0.1`.
- Bootstrap owner: `ate-setup` makes `ate-system:ate-client` an owner of the whole install by default, so whoever can
  mint a token for it owns every atespace. Set `ateapi.authz.bootstrapOwners` for any shared install.
- The bundled postgres claims a 500 GiB persistent disk, and its StatefulSet keeps the claim when it is deleted
  (`Retain`). Deleting a GKE cluster leaves the disk behind. Whoever deletes the cluster must delete the StatefulSet
  and the claim first, and wait for the disk. Should Substrate use a managed database (Cloud SQL) outside development,
  and could its size be configurable?
- `kubectl ate proxy` of `v1.0.1` fails on GKE: its PodCertificateRequest is rejected for a null `pkixPublicKey`,
  likely because it fills the alpha API's fields and GKE serves only the beta. Ask the Substrate maintainers; until
  then, live checks on GKE run in the cluster.
- Idle time after a resume: `sandboxd` restores its last activity from the snapshot, so an actor resumed without a
  request (by an operator, or by Substrate itself) looks idle at once and the controller suspends it at its next pass.
  Harmless for the connector, whose requests reset it; should the controller count idle time from the resume instead?

## 12. References

- Sandbox protocol: `camunda/connectors`, branch `agentic-ai/sandbox-protocol-docs` at `f8b0a2a`,
  https://github.com/camunda/connectors/blob/f8b0a2a/connectors/agentic-ai/docs/architecture/sandbox-protocol.md
- ADR 024 Sandbox protocol and lifecycle: same branch, `connectors/agentic-ai/docs/adr/024-sandbox-protocol-and-lifecycle.md`
- Gateway tool pattern: `connectors/agentic-ai/docs/architecture/extension-points.md`
- Agent Substrate: https://github.com/agent-substrate/substrate (`docs/concepts/architecture.md`,
  `docs/reference/api-guide.md`, `docs/guides/egress-traffic.md`, `api/ateapi/v1/ateapi.proto`)
