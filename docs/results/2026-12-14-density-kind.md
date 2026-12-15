# Sandbox density on kind, 2026-12-14

How many sandboxes run at once on one worker, and what happens to the rest? `hack/m4-density` creates N actors,
resumes all of them at once, and reports what runs after a wait. Kind cluster, Substrate `v1.0.1`, sandbox WorkerPool of
2 workers, each 4,000 millicores and 4,032 MiB (as `kubectl ate get worker` reports them), gVisor. The sandbox controller
was scaled to 0 for the runs (it suspends sandboxes resumed without a request at its next pass).

| Template | Per sandbox | Started | Running | Per worker | Worker allocation | Bound by |
| --- | --- | --- | --- | --- | --- | --- |
| `py312-v1` | 1,000 millicores, 1 GiB | 10 | 6 | 3 | 3,000 of 4,000 m; 3 GiB of 4,032 MiB | memory |
| `py312-small-v1` | 250 millicores, 256 MiB | 36 | 30 | 15 | 3,750 of 4,000 m; 3,840 of 4,032 MiB | memory |

## Findings

- **Placement goes by the template's declared limits, nothing else seen.** A worker takes sandboxes while the sum of
  their CPU and memory limits fits its capacity; no per-sandbox overhead showed. So per worker:
  `min(worker CPU / sandbox CPU, worker memory / sandbox memory)`. Four times smaller sandboxes, five times as many
  (the 1 GiB ones leave 960 MiB unused).
- **A sandbox that does not fit waits.** Its resume blocks until a running sandbox is suspended or ends; the router
  parks such requests and answers 503 after its budget, and the connector retries the job with a backoff. A full pool
  slows every tenant down.
- **Only running sandboxes take room.** Suspended ones are snapshots in object storage. With the controller's idle
  suspend (2 minutes), the pool holds the sandboxes that are computing, not every sandbox a process keeps.
- Not measured yet: how resume latency changes as a worker fills, disk use per sandbox, and the same on a larger
  cluster with node autoscaling.
