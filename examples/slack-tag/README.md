# Slack-tag coding agent on Camunda 8 + Agent Substrate

A Claude Tag-style Slack bot backed by [Agent Substrate](https://github.com/agent-substrate/substrate) and orchestrated
by a standard Camunda 8.10 BPMN process — with **zero custom workers** and **no GitHub write credentials inside the
sandbox**.

## How it works

1. **One Slack thread = one Camunda process instance** (`threadKey = channel + ":" + thread_ts`).
2. **Coding harness inside the sandbox:** Each turn invokes `pi` (`@mariozechner/pi-coding-agent`) inside a `dev-pi-v1`
   Substrate actor (`git`, `rg`, `fd`, `jq`, Python 3.12 with `pandas`/`matplotlib`/`pytest`, Node.js, Go).
   - Sessions are persisted in `/workspace/.pi-sessions` and survive Substrate's 30 s idle snapshot/hibernate cycle,
     resuming in under a second when someone replies in the thread.
   - `atenet-egress` injects the OpenRouter API key into outbound requests (`pi-github-ro` posture); the sandbox only
     sees a placeholder env var.
   - If a turn hits the `PT4M` protocol cap, BPMN automatically loops with `run-pi-turn <id> --continue` (up to 3
     continuations).
3. **Out-of-sandbox PR approval gate:**
   - The sandbox has **read-only** access to GitHub. To propose code changes, `pi` leaves edits in the cloned working
     tree and writes `/workspace/out/pr-request.json`.
   - A deterministic helper (`export-pr-tree --consume`) exports the changed text files as a GitHub Git Data API tree.
   - Camunda posts **Approve / Reject** buttons in Slack *and* opens a **Tasklist User Task** (`slack-pr-approval.form`).
     Clicking either interrupts the other.
   - Only after human approval do 5 modeled Camunda REST Connector tasks (`GET ref` → `POST trees` → `POST commits` →
     `POST refs` → `POST pulls`) push the branch and open the PR using `{{secrets.GITHUB_WRITE_TOKEN}}` outside the
     sandbox.

## Running locally on `kind` (no tunnel needed)

The BPMN uses **Camunda Inbound Webhooks** so the exact same process works on public Kubernetes/GKE clusters (Slack
posts straight to Camunda) and locally on `kind` (using the tiny `socket-bridge` forwarder).

1. **Build and load the `dev-pi` image** (or pull `ghcr.io/sijoma/c8-agentic-sandbox-k8s/sandbox-dev-pi:main` once CI
   publishes it):
   ```sh
   docker build -f images/dev-pi/Dockerfile -t sandbox-dev-pi:local .
   ```
   Register `deploy/templates/dev-pi-v1.yaml` with `kubectl ate create actor-template` (replacing `${SANDBOX_IMAGE}`
   with the image digest).

2. **Configure the `pi-github-ro` posture** on your connectors runtime by merging `posture-pi-github-ro.json` into
   `CAMUNDA_CONNECTOR_SUBSTRATE_POSTURES`, and create the `c8-sandbox-credentials/openrouter` Secret for `atenet-egress`.

3. **Set Camunda connector secrets** on the connectors runtime:
   - `SLACK_BOT_TOKEN` (`xoxb-...`)
   - `GITHUB_WRITE_TOKEN` (fine-grained PAT scoped to the repos you want PRs opened on — never mounted into Substrate)

4. **Create a Slack App** from `slack-app-manifest.yaml` and install it to your workspace.

5. **Deploy the BPMN & form** (`slack-tag.bpmn` and `slack-pr-approval.form`) to Camunda 8.10.

6. **Start the local Socket Mode forwarder** pointing at your `kind` connectors inbound webhook URLs:
   ```sh
   cd examples/slack-tag/socket-bridge
   SLACK_APP_TOKEN="xapp-..." \
   SLACK_SIGNING_SECRET="..." \
   WEBHOOK_MENTION_URL="http://localhost:8080/inbound/slack-tag-mention" \
   WEBHOOK_REPLY_URL="http://localhost:8080/inbound/slack-tag-reply" \
   WEBHOOK_APPROVAL_URL="http://localhost:8080/inbound/slack-tag-approval" \
   go run .
   ```

7. **Tag `@sandbox-bot` in a Slack channel** with a coding or data task.

## Running on a cluster with public ingress (GKE / cloud K8s)

Skip `socket-bridge`: disable Socket Mode in your Slack App, point Slack's Events API and Interactivity Request URLs at
your Camunda Connectors ingress endpoints (`/inbound/slack-tag-mention`, `/inbound/slack-tag-reply`,
`/inbound/slack-tag-approval`), and raise `memoryBytes` in `deploy/templates/dev-pi-v1.yaml` to `2147483648` (2 GiB).
