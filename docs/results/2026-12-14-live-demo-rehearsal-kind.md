# Live demo rehearsal on kind, 2026-12-14

`hack/demo-live` (up, start, sandbox) with the bookings review, `examples/bpmn/agent-review-demo.bpmn` with the
sandbox steps marked, controller idle suspend 30 seconds, model `gpt-oss-120b` through OpenRouter EU.

| Step | Result |
| --- | --- |
| `up`: checks, deploy, controller at 30 s, port-forwards | ok |
| `start` to the review task in Tasklist | 20 s; the agent called the sandbox 5 times in 9 s |
| Sandbox while the review waits | `RUNNING`, then `SUSPENDED` within 30 to 40 s |
| Follow-up as the reviewer | the same sandbox resumed; one more call; second review after 6 s |
| Approve | process `COMPLETED`; sandbox ended (tombstone) |

The follow-up in the rehearsal was short ("Recompute the totals with code and list duplicate payments."); the model
used the sandbox for it. No incident.
