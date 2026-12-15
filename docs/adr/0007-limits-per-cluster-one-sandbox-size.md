# Limits per Camunda cluster, one sandbox size

Status: accepted, 2026-12-14

All Camunda clusters share one sandbox WorkerPool, and Substrate `v1.0.1` has no quotas per atespace (upstream #3909).
To keep one cluster from taking the others' capacity:

- **Two limits per Camunda cluster**, set on its connectors runtime: `CAMUNDA_CONNECTOR_SUBSTRATE_MAX_SANDBOXES`
  (sandboxes that have not ended) and `..._MAX_RUNNING` (sandboxes running at once). Unset means no limit.
- **Over a limit the call waits**: a retryable `SANDBOX_LIMIT` error with a 60-second backoff, an incident in Operate
  once the job's retries run out. Idle suspend frees running sandboxes within a minute, so waiting usually succeeds.
- **The connector enforces them** from a list of the atespace's actors, cached five seconds. Soft: two replicas can pass
  a check at once. Where the operator of the Camunda cluster runs the connectors runtime, modelers cannot bypass it. When Substrate
  enforces quotas (#3909), its `ResourceExhausted` takes over and the connector's check can go.
- **One sandbox size**, 500 millicores and 512 MiB (`py312-data-v3`), no size choice for modelers. Placement reserves a
  sandbox's declared memory while it runs, and memory bounds density (`docs/results/2026-12-14-density-kind.md`):
  512 MiB fits 7 per 4 GiB worker against 3 at 1 GiB. A heavier size, if a case needs one, comes through a posture's
  template.
- **Idle suspend after 30 seconds** instead of 2 minutes: a running sandbox reserves its memory, a suspended one none,
  and a resume costs about 0.2 s. Sandboxes busy with a command are never suspended.

Open: the limit values, how far the pool is overcommitted, and whether 512 MiB fits real tasks (peak memory not measured).
Details in `docs/demo/tenancy-and-limits.md`.
