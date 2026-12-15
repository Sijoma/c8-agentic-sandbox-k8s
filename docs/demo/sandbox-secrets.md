# Secrets for code in a sandbox

How code in a sandbox calls an API that needs a key, without ever holding the key. The mechanism is Substrate's egress
credential injection; it works on kind with Substrate `v1.0.1` (`docs/results/2026-12-14-sandbox-secrets-kind.md`).
This page proposes how the connector uses it, and lists what is left to decide.

## How it works

```mermaid
flowchart LR
    code["Code in the sandbox"] -->|"https://api.example.com<br/>Authorization: placeholder"| gw["Substrate egress gateway"]
    gw -->|"policy: is this host allowed for this sandbox?"| gw
    gw -->|"ate-secret://k8s.io/default/ns/secret/key"| prov["Credential provider"]
    prov -->|"may this atespace read that namespace?"| sec[("Kubernetes Secret")]
    gw -->|"Authorization: Bearer the-real-key"| api["api.example.com"]
```

1. The sandbox's egress policy allows a host with an `https` rule. Its effect `replaceHeaders` names a header, a prefix
   and the secret, as an `ate-secret://` URI.
2. Code sends the header with any placeholder. The gateway terminates TLS (the sandbox trusts the gateway's CA through a
   trust bundle Substrate mounts), asks the credential provider for the secret, replaces the header and sends the request
   on over a new TLS connection.
3. The provider resolves a secret only for atespaces its policy grants the secret's namespace. Everything fails closed:
   no grant is a 403, an unreachable provider a 503, and the request never leaves without the key.

The proof: the key was not in the sandbox's environment, files, the API's response or the suspended snapshot, and the API
call succeeded.

## Proposal

Implemented in the connector, with postures in central configuration (`CAMUNDA_CONNECTOR_SUBSTRATE_POSTURES`) and the
element's `data.posture`; proven end to end on kind (`docs/results/2026-12-14-sandbox-secrets-kind.md`). The
configuration below uses the implemented shape, `credential` being the `ate-secret://` URI; a key name resolved against
the cluster's sandbox credentials is the next step.

**Postures with keys.** A posture (`SPEC.md` 7.2) is a named list of rules: hosts, and optionally a header with the key
to put in it. For example:

```yaml
camunda.connector.substrate.postures:
  github:
    template: py312-data-v2            # a template with the gateway's trust bundle
    rules:
    - hosts: [api.github.com]
      header: Authorization
      prefix: "Bearer "
      key: GITHUB_TOKEN                  # a key of the cluster's sandbox credentials, never a value
```

- **Who defines what.** An administrator defines postures per Camunda cluster: which hosts, which key goes where. The
  modeler picks a posture by name on the sandbox element. The model never names a key or a host it is not given: it only
  sees the tool description ("you can reach api.github.com; send `Authorization: placeholder`").
- **The connector** creates the sandbox's egress policy from the posture right after `CreateActor` (`SPEC.md` 6.1, step
  2b already plans `CreateActorEgressPolicy`). The posture is a creation parameter: every call with one request key must
  name the same posture. A posture with keys requires a template with the trust bundle.
- **Where the keys live: a separate set per Camunda cluster**, holding only keys meant for sandboxes. The provider's
  grant is per namespace, not per secret: granting the namespace that holds all connector secrets would let a posture
  reach any of them, the runtime's internal ones included. So:
  - **A hosted offering:** a second set of secrets per Camunda cluster, synced into a namespace of its own (for example
    `<cluster-id>-sandbox-credentials`), and the cluster's atespace granted that namespace only. Users would mark a
    secret as usable by sandboxes; it is then not readable by connectors.
  - **Self-Managed:** a Kubernetes Secret in a namespace the administrator grants the atespace, or a Vault or Google
    Secret Manager provider plugin.
- **Calls to Camunda itself** need no stored key: the gateway can inject an `actorJwt`, a short-lived token naming the
  sandbox that an API can verify against Substrate's issuer.

## What this does not stop

- **Misuse of the key on its host.** Rules match hostname and port only in `v1.0.1`, not path or method: code can do
  anything the key permits on that host. Keys must be scoped narrowly (read-only, one repository, one project).
- **Data sent to an allowed host.** Code can send what it read to a host the posture allows. The posture limits where,
  not what.
- **A wrong posture.** An administrator who points a key at the wrong host sends it there. Postures need review like
  connector secrets do.

## Open decisions

1. Where administrators define postures: central connector configuration (as specified), the Console per cluster, or
   both.
2. How users mark secrets as "for sandboxes", and how that reaches a separate Secret.
3. Whether the model may choose among several postures of an element, or each element has exactly one.
4. Audit: the provider logs every resolution with the actor and the secret name (seen on kind). Where that log goes, and
   whether Operate shows the posture on the tool call.
5. Rotation: whether a changed secret applies to running sandboxes at once (the provider resolves per request; caching
   not checked).
6. Path and method limits: ask the Substrate maintainers, or front sensitive APIs with a narrow proxy.
7. `v1.0.1` reads the provider's namespace policy only at start; `v1.1.0` reloads it. Granting a new Camunda cluster's
   namespace needs that reload.
