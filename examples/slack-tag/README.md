# Slack-tag AI coding agent on Camunda 8 + Agent Substrate

A Claude Tag-style Slack coding bot orchestrated by **Camunda 8.10's AI Agent Ad-Hoc Subprocess** and backed by
[Agent Substrate](https://github.com/agent-substrate/substrate) — with **zero custom workers**, **zero PATs**, and
**no GitHub write credentials inside the sandbox**.

## How it works

1. **One Slack thread = one Camunda process instance** (`threadKey = channel + ":" + thread_ts`). The thread stays
   open for replies for 24 hours after the agent's last answer; then the session ends and its sandbox is deleted. A new
   `@mention` starts a new session with a fresh sandbox, also in a thread whose earlier session has ended: the sandbox's
   request key comes from the mention, not the thread, because an ended sandbox stays `SANDBOX_GONE` under its key.
2. **Hybrid Camunda AI Agent (`slack-tag.bpmn`):** Camunda's AI Agent (`io.camunda.agenticai:aiagent:subprocess:2`)
   orchestrates each thread turn with four first-class BPMN tools visible in Operate:
   - `run_coding_agent` — runs `pi` (`@mariozechner/pi-coding-agent`) inside an isolated `dev-pi-v1` gVisor Substrate
     sandbox (`git`, `rg`, `fd`, `jq`, Python 3.12 with `pandas`/`matplotlib`/`pytest`, Node.js, Go). Sessions and
     `/workspace` persist across Substrate's 30 s idle snapshot/hibernate cycle and resume in under a second on reply.
     `atenet-egress` injects the OpenRouter key (`pi-github-ro` posture); the sandbox never holds real credentials.
   - `open_draft_pr` — calls `export-and-publish-pr.bpmn` → `publish-github-pr.bpmn` to export modified/added/deleted
     text and binary files from the sandbox and open a GitHub **Draft PR** via GitHub's Git Data API (`GET ref` →
     `POST blobs` → `POST trees` → `POST commits` → `POST refs` → `POST pulls`).
   - `list_accessible_repos` — lists all repositories installed on Camunda's GitHub App.
   - `read_github` — performs read-only GitHub REST API lookups (issues, PRs, repo metadata).
3. **Native Camunda GitHub App auth:** All GitHub tasks use Camunda's built-in `createGithubAppInstallationToken`
   function on `io.camunda:http-json:1` — short-lived installation tokens minted inside the Connectors runtime, never
   stored in Zeebe variables and never exposed to the sandbox.

## Running locally on `kind` (no tunnel needed)

The BPMN uses **Camunda Inbound Webhooks** so the same process works on Kubernetes clusters with public ingress (Slack posts
directly to Camunda) and locally on `kind` (using the `socket-bridge` forwarder).

1. **Deploy the image, template, posture, and BPMN processes to `kind` in one step:**
   ```sh
   hack/slack-tag-kind --kubeconfig /tmp/c8-kind.kubeconfig --context kind-kind
   ```
   *(Pass `--image ghcr.io/sijoma/c8-agentic-sandbox-k8s/sandbox-dev-pi:main` to skip building locally once published.)*

2. **Set Camunda connector secrets** on `camunda-connectors`:
   - `OPENROUTER_API_KEY` (used by Camunda's AI Agent connector)
   - `SLACK_BOT_TOKEN` (`xoxb-...`)
   - `GITHUB_APP_ID`, `GITHUB_APP_INSTALLATION_ID`, `GITHUB_APP_PRIVATE_KEY` (from a GitHub App with `Contents: Read & write` and `Pull requests: Read & write` installed on the target repos)

3. **Create the `camunda-tag` Slack App** from `slack-app-manifest.yaml` and install it to your workspace.

4. **Start the local Socket Mode forwarder** pointing at your `kind` connectors inbound webhook URLs:
   ```sh
   cd examples/slack-tag/socket-bridge
   SLACK_APP_TOKEN="xapp-..." \
   SLACK_SIGNING_SECRET="..." \
   WEBHOOK_MENTION_URL="http://localhost:18080/inbound/slack-tag-mention" \
   WEBHOOK_REPLY_URL="http://localhost:18080/inbound/slack-tag-reply" \
   go run .
   ```

5. **Tag `@camunda-tag` in a Slack channel** — e.g. `@camunda-tag which repos can you access?` or ask it to edit a repo
   and open a draft PR.

## Running on a cluster with public ingress (for example GKE)

Skip `socket-bridge`: disable Socket Mode in your Slack App, point Slack's Events API Request URL at your Camunda
Connectors ingress endpoints (`/inbound/slack-tag-mention`, `/inbound/slack-tag-reply`), and raise `memoryBytes` in
`deploy/templates/dev-pi-v1.yaml` to `2147483648` (2 GiB).
