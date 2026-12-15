# Tenancy and limits

How one Substrate installation serves many Camunda clusters (tenants) without one of them taking the capacity of the
others. The numbers come from `docs/results/2026-12-14-density-kind.md`.

**Decided (2026-12-14):** limits per Camunda cluster; over a limit the call waits and retries; enforced in the connector
until Substrate has quotas (#3909); one sandbox size, 512 MiB and 500 millicores (`py312-data-v3`), no size choice for
modelers; idle suspend after 30 seconds instead of 2 minutes. Built: `CAMUNDA_CONNECTOR_SUBSTRATE_MAX_SANDBOXES` and
`..._MAX_RUNNING`, unset means no limit. Still open: the limit values, overcommit, and whether 512 MiB fits the tasks
(peak memory of the review demo not measured yet).

## The risk

All tenants share one sandbox WorkerPool. Substrate `v1.0.1` has no limits per atespace: upstream issue #3909 (open)
proposes `max_actors` and `max_running_actors` per atespace, enforced in `CreateActor` and `ResumeActor`. Until then a
tenant can:

- **create sandboxes without end** (a modeler loops over many request keys): snapshot storage and database rows grow;
- **keep many sandboxes running** (many process instances computing at once): the pool fills, and every other tenant's
  requests wait at the router and are retried by the connector.

## What already limits it

| Lever | Effect | Where |
| --- | --- | --- |
| Sandbox size | Each sandbox gets the template's CPU and memory, enforced by gVisor. A worker holds `min(CPU / sandbox CPU, memory / sandbox memory)`: 3 of 1 GiB or 15 of 256 MiB on a 4 GiB worker | ActorTemplate |
| Idle suspend | A sandbox without a request for 30 seconds is suspended to a snapshot and frees its room. The pool holds what computes, not what waits | Sandbox controller |
| Lifetime and terminate | A sandbox ends with its process's terminate step, or after its lifetime (7 days here); the controller deletes it later | Connector, controller |
| Atespace per Camunda cluster | Each tenant's sandboxes, grants and keys are its own | Connector configuration |

What none of them gives: a cap per tenant.

## Proposal

**Two limits per tenant (per atespace):**

| Limit | Protects | Checked |
| --- | --- | --- |
| `maxSandboxes`: sandboxes that exist (not ended) | Storage, the control plane's database | When the connector creates a sandbox |
| `maxRunning`: sandboxes running at once | The shared pool: fairness between tenants | When the connector sends a request to a sandbox that is not running (the request would resume it) |

**Over the limit, the call waits; it does not fail at once.** The connector answers with a retryable error and a
backoff; the job retries, and an incident in Operate names the limit once retries run out ("this cluster runs 10 of
10 sandboxes"). Running sandboxes free up within minutes through idle suspend, so waiting usually succeeds. The protocol
has no error code for a quota, and adding one is the protocol owners' call (`SPEC.md` section 11).

**Where to enforce:**

1. **Now, in the connector:** count the tenant's sandboxes from Substrate (cached for a few seconds), compare, then
   create or call. A soft limit: two connector replicas can both pass the check at the same moment. Where the
   operator of the Camunda cluster runs the connectors runtime, a modeler cannot bypass it.
2. **Later, in Substrate (#3909):** hard limits at `CreateActor` and `ResumeActor`, answered with `ResourceExhausted`,
   which the connector already retries. Then the connector's own check can go. Worth contributing to.

**Sizing the pool.** Room needed ≈ the sum over tenants of the sandboxes computing at the same time, each times its
size; idle suspend keeps that far below the number of sandboxes. With `maxRunning` per tenant, the pool can be
overcommitted on purpose: the sum of all tenants' `maxRunning` larger than the pool, since tenants rarely peak together;
the node autoscaler adds workers when the pool runs full.

**One sandbox size.** 512 MiB and 500 millicores for every task; a heavier size only when a real case needs it, through a
posture's template.

## Decisions

Recorded in `docs/adr/0007-limits-per-cluster-one-sandbox-size.md`.

1. Limits per Camunda cluster. **Values open** (an example to start: `maxSandboxes` 100, `maxRunning` 10).
2. Over the limit: wait and retry. Decided.
3. Enforce in the connector now; Substrate #3909 later. Decided.
4. One size, 512 MiB and 500 millicores, no choice for modelers. Decided; to verify with the review demo's peak memory.
5. Overcommit: how far the sum of `maxRunning` may exceed the pool, and when the autoscaler adds workers. **Open.**

Not covered yet: disk per sandbox (the workspace's durable directory has no size limit set here), and a rate limit on
creating sandboxes.
