# Slack-tag AI coding agent on Camunda 8 + Agent Substrate

A Claude Tag-style Slack coding bot orchestrated by **Camunda 8.10's AI Agent Ad-Hoc Subprocess** and backed by
[Agent Substrate](https://github.com/agent-substrate/substrate) — with **zero custom workers**, **zero PATs**, and
**no GitHub write credentials inside the sandbox**.

## How it works

1. **One Slack thread = one session at a time** (`threadKey = channel + ":" + thread_ts`). An `@mention` is a message
   correlated by thread: in a thread without a running session it starts one; in a thread whose session runs it joins
   that session, which keeps its sandbox and memory. Thread replies without a mention reach a running session only. A
   session stays open for 24 hours after the agent's last answer, then ends and deletes its sandbox. A mention in a
   thread whose session has ended starts a new session with a fresh sandbox, which reads the thread so far
   (`conversations.replies`) as context. Slack's redeliveries and the second event of a mention in a thread are dropped
   by message id. The `socket-bridge` keeps no session state, so restarting it changes nothing.
   While the agent works, the thread shows it through Slack's agent session status (`agents.sessions.setStatus`:
   `processing` on every turn, `active` after each answer, `closed` when the session ends; bot scope `chat:write`).
   A status Slack cannot show is recorded as `slackStatus` and changes nothing else.
   The message that started a turn also gets a reaction while the agent works (`workingEmoji`, default
   `hourglass_flowing_sand`; bot scope `reactions:write`), taken off when the answer is posted; the result is
   `slackReaction`.
2. **Hybrid Camunda AI Agent (`slack-tag.bpmn`):** Camunda's AI Agent (`io.camunda.agenticai:aiagent:subprocess:2`)
   orchestrates each thread turn with four first-class BPMN tools visible in Operate:
   - `run_coding_agent` — runs `pi` (`@mariozechner/pi-coding-agent`) inside an isolated `dev-pi-v2` gVisor Substrate
     sandbox (`git`, `rg`, `fd`, `jq`, Python 3.12 with `pandas`/`matplotlib`/`pytest`, Node.js, Go). Sessions and
     `/workspace` persist across Substrate's 30 s idle snapshot/hibernate cycle and resume in under a second on reply.
     `atenet-egress` injects the OpenRouter key (`pi-github-ro` posture); the sandbox never holds real credentials.
     A call lasts at most 200 seconds, inside the sandbox's 4-minute limit per command: a longer task stops there
     with its work saved (`pi`'s session and `/workspace`), and the agent calls the tool again with the task `continue`
     (up to four times), so `pi` goes on where it stopped. Nothing runs between calls, so the sandbox can be suspended.
   - `propose_pr` — exports the modified/added/deleted text and binary files of a repository in the sandbox as a pull
     request proposal (`pendingPr`). It cannot open the pull request.
   - `list_accessible_repos` — lists all repositories installed on Camunda's GitHub App.
   - `read_github` — performs read-only GitHub REST API lookups (issues, PRs, repo metadata).

   The system prompt has the agent ask when a request does not say what to work on, explore a repository with one
   `run_coding_agent` call rather than many `read_github` calls, and propose a change once. The model is GLM 5.3 Flash
   with reasoning effort `low`, which kept each step near a second.
3. **A person approves every pull request.** After the agent's answer, a new proposal is posted in the thread with
   **Approve** and **Reject** buttons. Only a click on Approve by an allowlisted user (`allowedUsers`) opens it, through
   `publish-github-pr.bpmn`, as a GitHub **Draft PR** via GitHub's Git Data API (`GET ref` → `POST blobs` →
   `POST trees` → `POST commits` → `POST refs` → `POST pulls`); the message then shows the link. A click on Reject
   discards it; a click on an older proposal changes nothing. If GitHub refuses a step, such as an existing branch, the
   message says so instead of an incident. The agent learns the outcome with the next message in the thread. The
   `socket-bridge` sends the click to the `slack-tag-approval` webhook (Slack app setting: interactivity).
4. **Native Camunda GitHub App auth:** All GitHub tasks use Camunda's built-in `createGithubAppInstallationToken`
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
   WEBHOOK_APPROVAL_URL="http://localhost:18080/inbound/slack-tag-approval" \
   go run .
   ```

5. **Tag `@camunda-tag` in a Slack channel** — e.g. `@camunda-tag which repos can you access?` or ask it to edit a repo
   and open a draft PR.

## Running on a cluster with public ingress (for example GKE)

Skip `socket-bridge`: disable Socket Mode in your Slack App, point Slack's Events API Request URL at your Camunda
Connectors ingress endpoints (`/inbound/slack-tag-mention`, `/inbound/slack-tag-reply`), and raise `memoryBytes` in
`deploy/templates/dev-pi-v2.yaml` to `2147483648` (2 GiB). The Approve and Reject buttons need the `socket-bridge`,
which turns Slack's interaction payload into the JSON the `slack-tag-approval` webhook reads.
