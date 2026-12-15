# Sandbox controller on kind, 2026-12-13

`controller/` deployed as `deploy/kind/controller.yaml`, checked with
`hack/controller-smoke --kubeconfig <file> --context kind-kind`. Substrate `v1.0.1`, template `py312-v1`. The smoke
test deploys with short timings (idle 20 s, lifetime 150 s, tombstone retention 30 s), follows one actor, and restores
the defaults (2 min, 7 days, 24 h) at the end.

Result: **5 of 5 checks pass.**

| Check | Result |
| --- | --- |
| Actor runs after a request through the router | Pass |
| Idle actor suspended | Pass, after 28 s (idle 20 s plus a 10 s pass) |
| Stays suspended across later passes: the controller does not wake it with a status request | Pass |
| Actor past its lifetime is tombstoned | Pass, after 106 s of waiting (lifetime 150 s from creation) |
| Tombstone deleted after its retention | Pass, after 40 s (retention 30 s plus a pass) |

The M2 conformance suite (`2026-12-13-m2-conformance.md`) passes 11 of 11 with the controller running beside it.

## Behaviour worth knowing

- The first pass after deploying with a 30 s retention deleted the ten tombstones left by earlier conformance runs.
  That is the intended cleanup; with the default 24 h retention they would stay a day.
- The controller asks for status only of `RUNNING` actors. An actor that suspends between the list and the status
  request is resumed by that request and suspended again on a later pass (SPEC.md section 11, suspend race).
- Retention counts from the actor's last update, because the tombstone carries no time of its own.

## Unit coverage

`go test -race ./...` in `controller/`:

- `internal/reconcile`: every rule above against fakes, including the lifetime edge, a failed status, and a failure
  that must not stop the pass.
- `internal/substrate`: the gRPC calls against an in-memory `Control` server: paging, the tombstone update with the
  read version and a conflict retry, the synchronous suspend, and the guarded delete.
- `internal/router`: the status call over mutual TLS with an Ed25519 service CA, a rotated client certificate,
  rejection of an untrusted or misnamed router, and router answers that must never read as an idle sandbox.
