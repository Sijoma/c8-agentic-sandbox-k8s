# AGENTS.md

Brief for coding agents and contributors working in this repository.

## What this is

A sandbox for the Camunda AI Agent on Agent Substrate: a connector that implements Camunda's sandbox protocol, the
server inside each sandbox (`sandboxd`), a lifecycle controller, images, installs for kind and GKE, conformance checks
and demos. A proof of concept, cloud-neutral (ADR 0006).

## Read first

1. `README.md`: what it is and how to try it.
2. `SPEC.md`: what to build. Section 2 is the protocol baseline, section 6 the mapping, section 10 the milestones,
   section 11 the open questions.
3. The sandbox protocol and its ADR 024 in `camunda/connectors`, branch `agentic-ai/sandbox-protocol-docs`, at the
   commit in `SPEC.md` section 12.
4. `docs/adr/`: decisions taken while building.

## Rules

- **This repository is public.** No internal system names, hosts, cloud projects, people, plans or credentials, in
  files or commit messages; keep examples cloud-neutral ("a managed cluster, for example GKE"). CI checks every push
  and pull request (`.github/workflows/boundary.yaml`: gitleaks, and `hack/check-public-boundary` with a list kept
  outside the repository).
- **The protocol wins.** If `SPEC.md` and the sandbox protocol disagree, follow the protocol and fix the spec in the
  same change.
- **Protocol constants are not configuration:** `PT60S` default and `PT4M` maximum timeout, 30,000 output characters,
  8 MiB per file. Error messages are the exact strings from the protocol page.
- **Never change the AI Agent or the protocol from here.** Raise gaps as open questions in `SPEC.md` section 11.
- **No secrets in sandboxes.** No credentials or environment from the connector reach an actor.
- **No logging** of commands, command output or file content, in any component.
- **Pin versions.** The Substrate version is in `deploy/substrate.env`, the protocol commit in `SPEC.md`; change them
  only deliberately and update section 2.
- **Record decisions** as short ADRs in `docs/adr/`, and live runs in `docs/results/`.
- **Explicit cluster access.** Every script takes `--kubeconfig` and `--context` (or `--context` alone); never change
  the user's current kubeconfig context.

## Layout

| Directory | Language | Build and test |
| --- | --- | --- |
| `connector/` | Java 21, Camunda Connector SDK 8.10, Maven | `mvn verify`; `mvn package` attaches the `-runtime` jar for a connectors runtime. Element template in `connector/element-templates/` |
| `sandboxd/` | Go | `go test ./...` |
| `controller/` | Go | `go test -race ./...`; `hack/controller-smoke --kubeconfig <file> --context kind-kind` (live) |
| `test/conformance/` | Java, run in the cluster | `hack/m2-conformance --kubeconfig <file> --context kind-kind` (live; see `SPEC.md` M2) |
| `deploy/kind/`, `deploy/templates/` | YAML | Camunda 8.10 Helm values, conformance Job, controller and WorkerPool for kind; the sandbox templates |
| `deploy/slots/` | YAML | A Camunda cluster's slot (`hack/cluster-slot`): runtime, controller, the runtimes' allow-lists, the Slack-tag add-on |
| `deploy/gke/` | YAML, Bash | `install.sh` installs Substrate and the platform on GKE; `installer-job.yaml` runs it in the cluster from `images/substrate-installer` |
| `hack/` | Bash, Python | `hack/m0-preflight_test.sh`; shellcheck on the Bash scripts; `hack/kind-setup` (prepares kind); `hack/cluster-slot` (attaches a Camunda cluster to a shared install, ADR 0009); `hack/m1-smoke --context kind-kind` (live); `hack/m4-density` (sandboxes per worker); `hack/render-timeline` (Python). `hack/render-architecture` (the README's diagrams, architecture and isolation, from `hack/architecture/`). `hack/render-bpmn` (the README's process diagram, from `examples/bpmn/`, with `hack/bpmn/`). `hack/lib/kind.sh` holds the shared helpers |
| `images/` | Dockerfiles | Sandbox images (`py312`, and its target `data` with pandas), connectors runtimes (`connectors-bundle`, `connectors-sandbox`; built, not published), `connector-jar` (the jar alone, for an init container beside Camunda's unchanged runtime image), the installer. Build from the repository root |
| `examples/bpmn/` | BPMN | `m3a-substrate-sandbox.bpmn` (`hack/m3a-kind`); `agent-sandbox-demo.bpmn` (`hack/agent-demo`); `agent-review-demo.bpmn` with a Tasklist review (`hack/agent-review-demo`, `hack/demo-live`). The agent demos need an OpenRouter key |
| `.github/workflows/boundary.yaml` | GitHub Actions | gitleaks on the whole history; `hack/check-public-boundary` on the files and new commit messages, with the `INTERNAL_TERMS` secret |
| `.github/workflows/images.yaml` | GitHub Actions | Tests everything, builds the images for amd64 and arm64, pushes them to `ghcr.io/sijoma/c8-agentic-sandbox-k8s/` on `main`. `actionlint` checks it |

## Local Substrate

From a checkout of `agent-substrate/substrate` at the version and commit in `deploy/substrate.env`:

```sh
hack/create-kind-cluster.sh
export ATE_INSTALL_KIND=true
go run ./cmd/ate-setup deploy ate-system --credential-provider='{"name":"k8s.io"}' \
  --ingress-allowed-spiffe-ids=spiffe://cluster.local/ns/ate-system/sa/atenet-client
```

Check the Substrate quickstart for the exact flags of the pinned version. Then `hack/kind-setup --kubeconfig <file>
--context kind-kind [--data]` creates the sandbox WorkerPool, the atespace `c8-poc` and the ActorTemplates.
