# Agent demo on kind, 2026-12-14

An AI Agent in Camunda 8.10 that writes and runs code in a Substrate sandbox: `examples/bpmn/agent-sandbox-demo.bpmn`,
run by `hack/agent-demo`. Explainer: `docs/demo/agent-sandbox-explainer.html`.

| | |
| --- | --- |
| Camunda | 8.10.13, connectors runtime `connectors-bundle:8.10.11` with this connector |
| Agent | AI Agent Sub-process (`ai-agent-subprocess.v2`), OpenAI-compatible provider, completions API |
| Model | `openai/gpt-oss-120b` through `https://eu.openrouter.ai/api/v1` |
| Tool | `run_command`: this connector in Standalone mode, `command` from `fromAi()`, one request key per instance |
| Sandbox | `py312-v1`, posture `none` (no network), on kind |

## Run 1: Fibonacci primes

Task: which of the first 1,000 Fibonacci numbers are prime, with a deterministic test. Five tool calls, completed in
about two minutes:

1. Checks for `sympy`: not installed.
2. `pip install sympy`: fails, no network (posture `none`).
3. Its own Miller–Rabin and Lucas test: timed out after 60 s (a loop in the half-written Lucas part); the connector
   returned `timedOut: true` as a normal result.
4. Checks for `gmpy2`: not installed.
5. Miller–Rabin with 46 bases: 21 primes, indices 3, 4, 5, 7, 11, 13, 17, 23, 29, 43, 47, 83, 131, 137, 359, 431, 433,
   449, 509, 569, 571. Correct.

The answer claims the test is "provably deterministic up to 2^512"; that is wrong (fixed-base Miller–Rabin is proven
for far smaller numbers). The numbers are right, the explanation overclaims. The terminate task ended the sandbox.

## Run 2: a CSV in the sandbox

Task: write a week of made-up temperatures for Hamburg to `temps.csv`, then compute the mean, the warmest day and a
3-day moving average from the file. One tool call, correct numbers, sandbox ended.

## Findings

- **Connector secrets on 8.10 Self-Managed** come from environment variables only with the prefix `SECRET_`: the
  runtime rejects `OPENROUTER_API_KEY` and accepts `SECRET_OPENROUTER_API_KEY` for `{{secrets.OPENROUTER_API_KEY}}`
  (`camunda.connector.secretprovider.environment.prefix`). `deploy/kind/camunda-values.yaml` sets it from the optional
  Secret `camunda/openrouter`.
- **OpenRouter workspaces** can restrict regions and models. This key's workspace accepts only `eu.openrouter.ai` and
  `us.openrouter.ai`, and six models; `GET /api/v1/models/user` on the regional host lists them.
- **The same request key on every call** gives one sandbox per process instance without the model handling a handle:
  without a handle, the connector finds the existing actor for the key. The handle is kept for the terminate task.
- **Variables of a tool task** appear twice in the variable search (the task's scope and the agent's inner instance);
  `hack/agent-demo` pairs each command with its result by the task's scope key.
