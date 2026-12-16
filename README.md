  ____      _                 _           _       
 / ___| ___| |_ ___  _ __ ___| |__   ___ | |_ ___ 
| |  _ / _ \ __/ _ \| '__/ _ \ '_ \ / _ \| __/ __|
| |_| |  __/ || (_) | | |  __/ |_) | (_) | |_\__ \
 \____|\___|\__\___/|_|  \___|_.__/ \___/ \__|___/

![Cool Icon](icon.svg)

# c8-agentic-sandbox-k8s

A sandbox for the [Camunda](https://camunda.com) AI Agent on Kubernetes. The model writes code, Camunda runs it as a
job in an isolated sandbox on [Agent Substrate](https://github.com/agent-substrate/substrate), and the process keeps
the results, the files and the audit trail.

> Proof of concept. Not an official Camunda project.

## Why

Language models guess numbers; code computes them. An agent in a business process often needs to work on real data
(a bookings file, a claim's attachments, an export), wait hours or days for a person, and leave a trail an auditor
accepts. A sandbox inside the process gives all three:

- **Real data instead of guesses.** Documents from the process go into the sandbox; reports, charts and spreadsheets
  come back as Camunda documents.
- **State across long waits.** While a person reviews, the sandbox is suspended to a snapshot (no CPU, no memory) and
  resumes in a fraction of a second with its files and scripts.
- **Safe with code nobody wrote.** Code runs in gVisor on dedicated nodes, with no network and no credentials by
  default. Where code must call an API, Substrate's egress gateway adds the key on the way out; the sandbox never
  holds it.
- **Auditable.** Every command, output and file is a job and a variable in Operate.

## How it works

```text
AI Agent (Camunda) --tool call--> sandbox connector --gRPC--> Agent Substrate API     (create, suspend, end)
                                                    --HTTPS--> Substrate router --> sandbox actor (gVisor)
                                                                                     sandboxd: exec, files
sandbox controller: suspends idle sandboxes, ends expired ones, cleans up
```

The connector implements the sandbox protocol of the Camunda AI Agent
([`camunda/connectors`, branch `agentic-ai/sandbox-protocol-docs`](https://github.com/camunda/connectors/blob/f8b0a2a/connectors/agentic-ai/docs/architecture/sandbox-protocol.md)):
one tool, `sandbox_exec`, with a command, input documents and output files. Details in [SPEC.md](SPEC.md); the
project site in [`docs/site/`](docs/site/index.html) (open `index.html` in a browser).

| Directory | What it is |
| --- | --- |
| `connector/` | Java connector (Camunda Connector SDK 8.10) that implements the sandbox protocol on Substrate |
| `sandboxd/` | Go server inside each sandbox: runs commands, reads and writes files under `/workspace` |
| `controller/` | Go controller: idle suspend, lifetime, cleanup |
| `images/` | Sandbox images (Python; Python with pandas), the connectors runtime with this connector, the connector jar alone (for an init container beside Camunda's unchanged runtime image), the installer |
| `deploy/kind/`, `deploy/gke/`, `deploy/templates/` | Install on kind and on GKE, sandbox templates |
| `test/conformance/` | The image of the protocol conformance and isolation checks, run as a Job in the cluster; the checks are in `connector/src/test/` |
| `examples/` | BPMN processes (a bookings review with a person in the loop), demo data, an egress credential example |
| `hack/` | Scripts for kind: install, conformance, demos |
| `docs/` | Decisions (`adr/`), runs on kind (`results/`), design notes (`demo/`), the site (`site/`) |

## Status

| | |
| --- | --- |
| Protocol conformance | 11 of 11 checks, on kind and on GKE |
| Isolation | 13 of 13 checks: no private service, Camunda or Substrate component answers a sandbox, also with public egress |
| First call (create a sandbox and run code) | 165 ms p50 on GKE |
| Resume after suspend | about 0.2 s |
| End to end | Camunda 8.10 with the AI Agent, a Tasklist review loop, on kind and on GKE |
| AI Agent integration | Waits for the AI Agent's support of the sandbox protocol; the demo BPMN does the plumbing today |

## Try it on kind

You need bash 5, Docker with buildx, kind, kubectl, helm, Go 1.27, Java 21, Maven, jq, curl and envsubst, and a checkout of
`agent-substrate/substrate` at the version and commit in [`deploy/substrate.env`](deploy/substrate.env). Build its
`kubectl` plugin from that checkout and put it on your `PATH`: `go build -o <dir-on-PATH>/kubectl-ate ./cmd/kubectl-ate`.

The kind scripts build the images they need and push them to kind's local registry. Images on
`ghcr.io/sijoma/c8-agentic-sandbox-k8s/` exist once CI has run on `main` and the packages are public (a maintainer sets
the visibility of a new package by hand); the GKE install uses them.

1. Install Substrate on kind, from the Substrate checkout (see its quickstart for the pinned version):

   ```sh
   hack/create-kind-cluster.sh
   export ATE_INSTALL_KIND=true
   go run ./cmd/ate-setup deploy ate-system --credential-provider='{"name":"k8s.io"}' \
     --ingress-allowed-spiffe-ids=spiffe://cluster.local/ns/ate-system/sa/atenet-client
   ```

2. From this repository, with an explicit kubeconfig and context:

   ```sh
   hack/kind-setup --kubeconfig <file> --context kind-kind --data # WorkerPool, atespace c8-poc, sandbox templates
   hack/m1-smoke --context kind-kind                              # sandbox images and sandboxd
   hack/m2-conformance --kubeconfig <file> --context kind-kind    # the protocol conformance suite
   hack/m3a-kind --kubeconfig <file> --context kind-kind          # Camunda 8.10 with the connector
   ```

3. The bookings review with an AI Agent. It needs an OpenRouter key in the Secret `camunda/openrouter` and the
   connectors runtime on the template `py312-data-v1` (`hack/kind-setup --data` creates it); the header of
   `hack/agent-review-demo` lists the steps.

   ```sh
   hack/demo-live --kubeconfig <file> --context kind-kind up
   hack/demo-live --kubeconfig <file> --context kind-kind start
   hack/demo-live --kubeconfig <file> --context kind-kind sandbox  # watch the sandbox suspend and resume
   ```

On GKE, [`deploy/gke/install.sh`](deploy/gke/install.sh) installs Substrate and the platform on a cluster with the
pod-certificate APIs and a sandbox node pool ([SPEC.md section 3.2](SPEC.md#32-a-managed-cluster-gke)).

## Attach a Camunda cluster

One Substrate install can serve several Camunda clusters. `hack/cluster-slot` gives one cluster a slot of its own
(ADR 0009): an atespace, a connectors runtime with the cluster's client, and a sandbox controller, beside the cluster's
own connectors runtime, which keeps its jobs. It needs a kubeconfig for the cluster that runs Substrate and a client
env file for the Camunda cluster (`CAMUNDA_REST_ADDRESS`, `CAMUNDA_GRPC_ADDRESS` and an OIDC client of it); a platform
that manages Camunda clusters usually has a command that writes one.

```sh
hack/cluster-slot attach --kubeconfig <file> --context <ctx> --cluster <id> --client-env-file <file>  # sandbox runtime
hack/cluster-slot start  --kubeconfig <file> --context <ctx> --cluster <id>          # smoke test, no model needed
hack/cluster-slot attach ... --runtime demo --secrets-file <file with OPENROUTER_API_KEY>
hack/cluster-slot start  ... --process review                                         # the bookings review
hack/cluster-slot attach ... --runtime slack-tag --secrets-file <file>                 # examples/slack-tag
hack/cluster-slot detach --kubeconfig <file> --context <ctx> --cluster <id>
```

## License

[Apache License 2.0](LICENSE); third-party material in [NOTICE](NOTICE). The vendored Substrate API
(`connector/src/main/proto/`) is Apache 2.0 by The Agent Substrate Authors.

This repository grants no rights to Camunda software. Camunda 8, which the kind scripts install, and the Camunda
images the two connectors runtime images are built on come with Camunda's own license terms; this repository does not
publish those images. Camunda, Operate and Tasklist are trademarks of Camunda Services GmbH, used here to describe
what this project works with.
