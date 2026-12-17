#!/usr/bin/env python3
"""Generates docs/architecture.excalidraw: the architecture of the sandbox for the Camunda AI Agent.

Edit the layout here and run hack/render-architecture, which writes the .excalidraw scene and its SVG for the README.
The .excalidraw file also opens on excalidraw.com; changes made there are lost on the next run of this script.
"""
import sys

from excalidraw import arrow, base, box, reset, text, write, zone

reset(7)

CAMUNDA, SUBSTRATE, OUT = "#e8590c", "#1971c2", "#495057"
text(40, 30, "Sandbox for the Camunda AI Agent on Agent Substrate", size=30)
text(40, 74, "The model's code runs in an isolated gVisor sandbox; Camunda orchestrates, Substrate executes, keys stay outside.",
     size=17, color="#495057")
text(40, 100, "1 create or resume a sandbox (gRPC)  ·  2 run code, read and write files (mTLS)  ·  "
     "3 the sandbox's outbound HTTPS: LLM calls get the key added, GitHub is read-only", size=15, color=SUBSTRATE)

zone(30, 130, 430, 640, "Camunda 8 cluster", "#fff4e6", CAMUNDA)
zeebe = box(70, 190, 350, 80, "Zeebe engine\nBPMN process, Operate, Tasklist", fill="#ffe8cc", stroke=CAMUNDA)
agent = box(70, 320, 350, 80, "AI Agent\n(ad-hoc sub-process: tool calls)", fill="#ffe8cc", stroke=CAMUNDA)
conn = box(70, 450, 350, 110, "Connectors runtime\n+ Substrate sandbox connector\nrequest keys, postures, limits",
           fill="#ffd8a8", stroke=CAMUNDA)
hooks = box(70, 640, 350, 70, "Inbound webhooks\n(example: Slack-tag)", fill="#ffe8cc", stroke=CAMUNDA, dashed=True)

zone(520, 130, 700, 640, "Kubernetes cluster with Agent Substrate", "#e7f5ff", SUBSTRATE)
api = box(560, 190, 300, 80, "ate-api-server\ncreate, suspend, resume, end", fill="#d0ebff", stroke=SUBSTRATE)
ctl = box(900, 190, 280, 80, "Sandbox controller\nidle suspend after 30 s, lifetime", fill="#d0ebff", stroke=SUBSTRATE)
router = box(560, 320, 300, 80, "atenet-router\nmTLS with pod certificates", fill="#d0ebff", stroke=SUBSTRATE)
egress = box(900, 320, 280, 80, "atenet-egress\nallow-list per posture,\ninjects API keys", fill="#fff3bf", stroke="#e67700")
base("rectangle", 560, 440, 620, 180, fill="#ebfbee", stroke="#2f9e44", strokeStyle="dashed")
text(782, 595, "gVisor worker pool: one atespace per cluster", size=16, color="#2f9e44")
sb1 = box(590, 490, 170, 100, "sandbox\nsandboxd:\nexec, files", fill="#d3f9d8", stroke="#2f9e44")
sb2 = box(790, 490, 170, 100, "sandbox\nsandboxd:\nexec, files", fill="#d3f9d8", stroke="#2f9e44")
sb3 = box(990, 490, 170, 100, "suspended\nsandbox\n(no CPU, no RAM)", fill="#ffffff", stroke="#2f9e44", dashed=True)
snap = box(560, 670, 300, 70, "Snapshot storage\n(object store)", fill="#d0ebff", stroke=SUBSTRATE)

zone(1280, 130, 300, 640, "Outside", "#f8f9fa", OUT)
llm = box(1310, 320, 240, 70, "LLM API", fill="#ffffff", stroke=OUT)
gh = box(1310, 440, 240, 70, "GitHub", fill="#ffffff", stroke=OUT)
base("rectangle", 1296, 556, 268, 112, fill="#fff9db", stroke="#f08c00", strokeStyle="dashed")
text(1308, 564, "Hosted by the customer", size=16, color="#f08c00")
bridge = box(1310, 592, 240, 64, "Slack socket bridge\n(example: Slack-tag)", fill="#ffffff", stroke="#f08c00", dashed=True)
slack = box(1310, 700, 240, 50, "Slack", fill="#ffffff", stroke=OUT, dashed=True)

arrow(zeebe, "b", agent, "t")
arrow(agent, "b", conn, "t", "tool call = job", lx=78, ly=-12)
arrow(conn, "r", api, "l", via=[(480, 505), (480, 230)], color=SUBSTRATE)
text(526, 204, "1", size=20, color=SUBSTRATE)
arrow(conn, "r", router, "l", via=[(500, 505), (500, 360)], color=SUBSTRATE)
text(526, 334, "2", size=20, color=SUBSTRATE)
arrow(router, "b", sb1, "t", color=SUBSTRATE)
arrow(sb2, "t", egress, "b", via=[(875, 422), (1040, 422)], color="#e67700")
text(950, 398, "3", size=20, color="#e67700")
arrow(egress, "r", llm, "l", "+ key", color="#e67700", ly=-24)
arrow(egress, "r", gh, "l", via=[(1240, 360), (1240, 475)], color="#e67700")
arrow(ctl, "l", api, "r", color=SUBSTRATE)
text(836, 278, "suspend idle,\nend expired", size=15, color=SUBSTRATE, align="center", w=90)
arrow(sb1, "b", snap, "t", "suspend /\nresume", color=SUBSTRATE, both=True, lx=46, ly=-16)
arrow(slack, "t", bridge, "b", color=OUT, dashed=True, both=True)
arrow(bridge, "l", hooks, "b", via=[(1250, 624), (1250, 760), (245, 760)], color=OUT, dashed=True)
text(466, 736, "events", size=15, color=OUT)
arrow(hooks, "t", conn, "b", color=CAMUNDA, dashed=True)
arrow(conn, "l", gh, "r", via=[(40, 505), (40, 790), (1596, 790), (1596, 475)], color=CAMUNDA, dashed=True)
text(560, 796, "draft PRs through the GitHub App; its key stays in Camunda, a sandbox cannot push", size=15, color=CAMUNDA)

write(sys.argv[1])
