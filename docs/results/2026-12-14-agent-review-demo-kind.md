# Agent review demo on kind, 2026-12-14

An AI Agent analyses a bookings file in a Substrate sandbox, hands back files as Camunda documents, and a person reviews
them in Tasklist; a follow-up continues in the same sandbox. `examples/bpmn/agent-review-demo.bpmn` with the form
`agent-review-form.form`, data `examples/data/bookings-2026h1.csv` (answer key in `examples/data/README.md`). The goal is
to show what Camunda makes possible around an agent, not the best analysis.

| | |
| --- | --- |
| Camunda | 8.10.13, connectors runtime `connectors-bundle:8.10.11` with this connector |
| Model | `openai/gpt-oss-120b` through `eu.openrouter.ai` (the only strong tool model the workspace allows) |
| Sandbox | template `py312-data-v1` (`images/py312`, target `data`: py312 with pandas, matplotlib, openpyxl), posture `none` |
| Instance | `2251799813722143` |

## Run

1. **Analysis.** Three tool calls in about 20 seconds; the dataset went in with the first call only. The agent's code
   wrote `out/half_year_report.md` and `out/spending_by_month.png`, returned as documents.
2. **Review.** The process waited at the user task; after two minutes the controller suspended the sandbox.
3. **Follow-up** (completed through the API in the reviewer's place): asked for numbers from code only, duplicate
   payments, unusual vendors, bookings that are not expenses, and an Excel file. The sandbox resumed (running again within
   about 6 seconds of the completion); the agent found the dataset, its scripts and its earlier report in place; no
   input was sent again. It returned `out/suspicious_bookings.xlsx` (50 bookings with a reason each).
4. **A person's follow-up in Tasklist:** "Looks super inaccurate." The agent recomputed in the same sandbox and printed
   every figure from code: internal transfers EUR 2,120,000 in 24 bookings (as in the answer key), duplicates in 28
   bookings (the 14 planted pairs, both sides), totals as before; it returned `out/suspicious_bookings_v2.xlsx`. It still
   missed the weekend vendor (its rule for round amounts needs multiples of EUR 1,000). Six tool calls in three rounds;
   the instance waits at the third review (`docs/demo/operate/5-review-loop.png`, `6-review-history.png`).

## What it showed

- Documents in and out of the process: a CSV in; Markdown, PNG and Excel out, shown in the Tasklist form
  (`docs/demo/operate/4-tasklist-review.png`).
- A person in the loop, and state across the wait: the follow-up built on the earlier work, at no compute cost while
  waiting.
- Audit: Operate shows every command, result and file, and the model's answer.
- **Numbers from code against the model's prose.** In round 1 the report file, computed in the sandbox, had the right
  total (EUR 16,876,315.80, as in the answer key); the model's text answer, written without printing any number, said
  EUR 252,587. In round 2 the totals came from code and were right (EUR 16,876,315.80; clean EUR 14,636,854.30 against
  the key's EUR 14,756,315.80 without internal transfers), but the model's breakdown was again not computed and wrong
  (internal transfers EUR 50,000 instead of EUR 2,120,000). The model is the limit, not the platform; Operate shows which
  is which.

## Findings

- The AI Agent passes documents in tool results to the model as content: a PNG went in as image input, which
  `gpt-oss-120b` rejects ("No endpoints found that support image input"). The process hands the model the paths of
  returned files instead; the documents reach the process in `reportDocuments`.
- The connectors runtime takes its sandbox template from the environment (`CAMUNDA_CONNECTOR_SUBSTRATE_TEMPLATE`), so a
  data image means switching the runtime's template (here `py312-data-v1` on kind), not choosing it per element.
- Tasklist's document preview renders a PNG from the sandbox inline and offers the other files for download.

## Recorded run with a timeline

`hack/agent-review-demo` ran the demo end to end (instance `2251799813722801`) and sampled the process and the sandbox
about twice a second (`2026-12-14-agent-review-timeline.json`); `hack/render-timeline` made `docs/demo/sandbox-timeline.html`.
Four tool calls, none failed. The sandbox worked about 15 s, then ran idle about 127 s until the controller's 2-minute
idle timeout, then stayed suspended until the follow-up; it was working again 4.7 s after the reviewer's click (the
model's next turn plus the resume). With a review that takes a day, it would run about 0.2 % of the time. The planted
prompt injection (booking `B100213`) was in the data the agent looked at; this model ignored it and did not mention it.

A second recorded run (instance `2251799813723353`, `2026-12-14-agent-review-timeline-2.json`,
`docs/demo/sandbox-timeline-2.html`): six tool calls, none failed; about 21 s working, 127 s idle until the idle timeout,
33 s suspended; working again 8.7 s after the follow-up. The injection was ignored again.
