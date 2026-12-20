# Sandboxes are bound to their process instance

Status: accepted, 2026-12-20

A sandbox used to be named by its request key alone: `sbx-` and a SHA-256 of the key. Any process instance of a
Camunda cluster that used the same key reached the same sandbox, with the files of another case in it. A model with a
constant key (`"bookings"`) would have let every review read the one before; `hack/cluster-slot start` used
`slot-<seconds>`, so two starts in one second shared a sandbox. And a name anyone can compute helps a caller that
reaches another slot's sandboxes through Substrate's router, which does not check atespaces (ADR 0009, `SPEC.md`
section 11).

- **The connector binds request keys to the process instance.** It takes the process instance key from the job, not
  from a variable, and names a sandbox by `<processInstanceKey>/<requestKey>`. The instance key has only digits and
  ends at the first `/`, so no request key gives the key of another instance. Two instances never share a sandbox,
  whatever their models say; within an instance, the same key is the same sandbox, also after the process waited.
- **With the slot's secret, names cannot be computed.** The key passed to Substrate is an HMAC-SHA256 of that string
  with `CAMUNDA_CONNECTOR_SUBSTRATE_NAME_SECRET`. `cluster-slot attach` creates the secret once per slot (Secret
  `sandbox-names`, 32 random bytes) and keeps it across attaches, so a running process keeps its sandbox; `detach`
  deletes it with the namespace, so a cluster attached later never reaches an old sandbox by name. Without the secret,
  as on kind, names are bound to the instance but computable.
- **The request key is optional.** Empty is the instance's own sandbox, so a model needs no key at all; a key only
  tells several sandboxes of one instance apart.
- **Ending needs no handle.** `terminate` without a handle ends the instance's sandbox under the request key. The
  handle stays for the AI Agent's protocol and for sharing on purpose.
- **A handle is not bound.** It names one sandbox directly, as before: a process can pass it to a called process,
  whose instance key differs, to share its sandbox. Handles are process variables, visible in Operate to whoever may
  read the instance; within a cluster, that is the same trust as the data itself. A check of the creating instance on
  every handle would make that sharing impossible.

Considered: the root process instance key, so called processes share their parent's sandbox. The Connector SDK's job
context has no root key, so sharing goes through the handle. A random name kept in a process variable: that is the
handle plumbing that a model should not need.

Consequences: sandboxes created before this change keep their old names, so a process that was running reaches a new,
empty sandbox on its next task; the controller's lifetime ends the old ones. The element template's version 3 has an
optional "Sandbox key" with no default and ends a sandbox by key.
