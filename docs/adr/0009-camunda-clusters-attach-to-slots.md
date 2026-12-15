# Camunda clusters attach to slots of a shared install

Status: accepted, 2026-12-15

One Substrate install on a Kubernetes cluster can serve several Camunda clusters, for example on a managed platform
that installs Substrate once per environment. `hack/cluster-slot attach` gives one Camunda cluster a **slot**: a
namespace `c8-cluster-<n>` with an atespace of the same name, whose only editors are the slot's two ServiceAccounts, a
connectors runtime that holds that cluster's client, and a sandbox controller (`deploy/slots/`). `detach` removes all
of it. Nothing of the Camunda cluster changes, neither its namespace nor its own connectors runtime.

- **Slots, not a namespace per cluster.** Substrate's router matches caller SPIFFE IDs exactly and reads its list at
  start. The GKE install allows four slots up front (`deploy/gke/substrate-install.yaml`), so attaching never restarts
  the shared router. On kind, `--add-to-router` adds a slot and restarts it.
- **The client comes from outside.** The script takes a client env file (`CAMUNDA_REST_ADDRESS` and the OIDC client,
  or `CAMUNDA_CLIENT_AUTH_METHOD=none`); creating and revoking the client is the platform's job. The script stays
  cloud-neutral and holds no platform's API.
- **Runtimes beside the cluster's own.** `sandbox`: Camunda's plain connectors runtime with only the sandbox connector,
  on a job type the cluster's runtime does not serve. `demo` and `slack-tag`: the connectors bundle with an outbound
  allow-list (`CONNECTOR_OUTBOUND_ENABLED`), the AI Agent on a job type of its own
  (`CONNECTOR_AI_AGENT_SUBPROCESS_TYPE`), and inbound only what the example needs, so they take none of the cluster's
  own runtime's jobs. The script rewrites the job type in the BPMNs it deploys.
- **Credentials of sandboxes in a namespace of their own.** For `slack-tag`, the sandboxes' model key lives alone in
  `${SLOT}-egress`, and the credential provider's namespace policy lets only the slot's atespace read it; the
  runtime's Slack and GitHub secrets stay in the slot namespace, which no sandbox can reach.

Limits: four slots per install. The router checks who may call it, not which atespace a caller may reach (`SPEC.md`
section 11): the slots separate clusters by atespace and access policy, not yet by the router.
