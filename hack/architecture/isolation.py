#!/usr/bin/env python3
"""Generates docs/isolation.excalidraw: what keeps one sandbox from another, from the platform and from secrets.

Edit the layout here and run hack/render-architecture, which writes the .excalidraw scene and its SVG.
"""
import sys

from excalidraw import arrow, base, box, reset, text, write, zone

reset(11)
GREEN, RED, BLUE, AMBER, GREY = "#2f9e44", "#e03131", "#1971c2", "#e67700", "#495057"

text(40, 30, "How sandboxes are kept apart", size=30)
text(40, 74, "Each sandbox has its own kernel, reaches nothing except through Substrate's two gateways, and holds no secret.",
     size=17, color=GREY)

# The worker: two sandboxes, each in its own gVisor kernel, on the node's kernel.
zone(420, 130, 720, 470, "Worker pod on a sandbox node", "#ebfbee", GREEN)
a = box(460, 190, 290, 250, "Sandbox A\n\nits own gVisor kernel\n(user-space)\n\nown processes, memory\nand files (/workspace)\n\n"
        "CPU and memory capped\nby its template", fill="#d3f9d8", stroke=GREEN, size=16)
b = box(810, 190, 290, 250, "Sandbox B\n\nits own gVisor kernel\n(user-space)\n\nown processes, memory\nand files (/workspace)\n\n"
        "CPU and memory capped\nby its template", fill="#d3f9d8", stroke=GREEN, size=16)
arrow(a, "r", b, "l", color=RED, dashed=True, both=True)
text(751, 330, "no\ndirect\npath\n(not yet\ntested)", size=13, color=RED, align="center", w=58)
box(660, 480, 440, 90, "The node's Linux kernel:\nsandbox code never calls it;\ngVisor answers every system call itself.",
    fill="#f1f3f5", stroke=GREY, size=15)

# In: only through the router, only for allowed callers.
zone(20, 130, 360, 470, "In", "#e7f5ff", BLUE)
ok = box(50, 190, 300, 70, "The slot's connectors runtime\nand sandbox controller", fill="#d3f9d8", stroke=GREEN, size=16)
router = box(50, 320, 300, 80, "atenet-router\nmTLS with pod certificates,\nallow-list of callers", fill="#d0ebff", stroke=BLUE, size=16)
other = box(50, 480, 300, 70, "Any other pod,\nalso another sandbox", fill="#ffffff", stroke=RED, size=16, dashed=True)
arrow(ok, "b", router, "t", color=GREEN)
text(208, 276, "allowed", size=15, color=GREEN)
arrow(other, "t", router, "b", color=RED, dashed=True)
text(208, 438, "refused", size=15, color=RED)
arrow(router, "r", a, "l", color=BLUE, via=[(400, 360), (400, 315)])
text(386, 288, "in", size=15, color=BLUE)

# Out: only through the egress gateway, only to what the posture allows.
zone(1180, 130, 380, 470, "Out", "#fff9db", AMBER)
egress = box(1210, 320, 320, 80, "atenet-egress\nallow-list per posture;\nadds the API key on the way out", fill="#fff3bf",
             stroke=AMBER, size=16)
allowed = box(1210, 190, 320, 70, "An allowed host, e.g. the LLM API\n(the sandbox never sees the key)", fill="#d3f9d8",
              stroke=GREEN, size=16)
refused = box(1210, 440, 320, 140, "Refused, tested on kind and GKE:\nKubernetes API, kubelet,\ncloud metadata, Camunda,\n"
              "Substrate itself, private services\n(by name and by address)", fill="#ffffff", stroke=RED, size=15, dashed=True)
arrow(b, "r", egress, "l", color=AMBER, via=[(1160, 315), (1160, 360)])
text(1146, 288, "out", size=15, color=AMBER)
arrow(egress, "t", allowed, "b", color=GREEN)
text(1378, 276, "allowed", size=15, color=GREEN)
arrow(egress, "b", refused, "t", color=RED, dashed=True, start=(1420, 400), end=(1420, 440))
text(1440, 412, "refused", size=15, color=RED)

# Below: snapshots, secrets, and the gaps.
snap = box(460, 650, 300, 90, "Snapshot storage\nsuspended sandboxes; workers cannot\nread it, a token per sandbox does",
           fill="#d0ebff", stroke=BLUE, size=15)
creds = box(800, 650, 300, 90, "Credential provider\neach atespace reads only\nits own secret namespace", fill="#d0ebff",
            stroke=BLUE, size=15)
arrow(a, "b", snap, "t", color=BLUE, both=True, start=(560, 440), end=(560, 650))
text(570, 606, "suspend / resume", size=14, color=BLUE)
arrow(creds, "r", egress, "b", color=AMBER, dashed=True, via=[(1150, 695), (1150, 418), (1250, 418)], end=(1250, 400))
text(1108, 668, "keys", size=15, color=AMBER)
base("rectangle", 20, 640, 400, 110, fill="#fff4e6", stroke=AMBER, strokeStyle="dashed")
text(36, 650, "Gaps, open:\n1. sandbox to sandbox is blocked by design,\n   not yet covered by a test\n"
     "2. the router checks who calls, not which\n   atespace the caller may reach (upstream)", size=15, color=AMBER)

write(sys.argv[1])
