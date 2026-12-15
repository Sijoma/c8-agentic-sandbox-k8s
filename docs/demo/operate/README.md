# Operate screenshots of the agent demo

Run of 2026-12-14 on kind (`hack/agent-demo`), instance `2251799813720960`: "Simulate 10,000 rolls of two dice with a
fixed random seed, save the results to rolls.csv, then read the file back and compare the observed frequency of each sum
with the exact probability." One tool call; the process took 4 seconds.

1. `1-instance.png`: the process and the instance history, all completed.
2. `2-tool-call-input.png`: the tool task inside the AI Agent and its input mapping; the model supplies only `command`.
3. `3-tool-call-result.png`: the full `toolCallResult`: status, sandbox handle, exit code, output, timeout.
4. `4-tasklist-review.png`: the review demo (`examples/bpmn/agent-review-demo.bpmn`) waiting for a person in Tasklist:
   the agent's findings and the files from its sandbox (a report, a chart drawn in the sandbox, an Excel file).
5. `5-review-loop.png`: the review demo in Operate after three rounds (instance `2251799813722143`): the loop from
   "Approved?" back to the agent, the review waiting, the dataset as a document, `datasetStaged`, the reviewer's
   follow-up.
6. `6-review-history.png`: the same instance with the history open: three agent rounds and their tool calls, a review
   between each.
7. `7-sandbox-timeline.png`: `docs/demo/sandbox-timeline.html` rendered: one run of the review demo (instance
   `2251799813722801`) as a timeline of the process, the tool calls and the sandbox's state.
8. `7b-sandbox-timeline-chart.png`: the chart of 7-sandbox-timeline.png alone, for the project page.
