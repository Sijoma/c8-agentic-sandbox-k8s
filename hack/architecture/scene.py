#!/usr/bin/env python3
"""Generates docs/architecture.excalidraw: the architecture of the sandbox for the Camunda AI Agent.

Edit the layout here and run hack/render-architecture, which writes the .excalidraw scene and its SVG for the README.
The .excalidraw file also opens on excalidraw.com; changes made there are lost on the next run of this script.
"""
import json
import random
import sys

random.seed(7)
elements = []
FONT = 1  # Virgil, Excalidraw's hand-drawn font


def eid(prefix):
    return f"{prefix}-{len(elements)}"


def base(kind, x, y, w, h, **kw):
    e = {
        "id": kw.pop("id", eid(kind)), "type": kind, "x": x, "y": y, "width": w, "height": h, "angle": 0,
        "strokeColor": kw.pop("stroke", "#1e1e1e"), "backgroundColor": kw.pop("fill", "transparent"),
        "fillStyle": kw.pop("fillStyle", "solid"), "strokeWidth": kw.pop("strokeWidth", 2),
        "strokeStyle": kw.pop("strokeStyle", "solid"), "roughness": 1, "opacity": 100, "groupIds": [],
        "frameId": None, "roundness": kw.pop("roundness", {"type": 3}), "seed": random.randint(1, 2**31),
        "version": 1, "versionNonce": random.randint(1, 2**31), "isDeleted": False, "boundElements": [],
        "updated": 1, "link": None, "locked": False,
    }
    e.update(kw)
    elements.append(e)
    return e


def text(x, y, s, size=18, color="#1e1e1e", align="left", container=None, w=None):
    lines = s.split("\n")
    width = w if w is not None else max(len(line) for line in lines) * size * 0.56
    height = len(lines) * size * 1.25
    t = base("text", x, y, width, height, stroke=color, roundness=None, text=s, originalText=s, fontSize=size,
             fontFamily=FONT, textAlign=align, verticalAlign="middle" if container else "top",
             containerId=container["id"] if container else None, baseline=int(size * 0.9), lineHeight=1.25)
    if container:
        container["boundElements"].append({"type": "text", "id": t["id"]})
    return t


def box(x, y, w, h, label, fill="#ffffff", stroke="#1e1e1e", size=17, dashed=False):
    r = base("rectangle", x, y, w, h, fill=fill, stroke=stroke, strokeStyle="dashed" if dashed else "solid")
    lines = label.split("\n")
    th = len(lines) * size * 1.25
    text(x + 8, y + (h - th) / 2, label, size=size, align="center", container=r, w=w - 16)
    return r


def zone(x, y, w, h, title, fill, stroke):
    base("rectangle", x, y, w, h, fill=fill, stroke=stroke, strokeStyle="dashed", strokeWidth=2, roundness={"type": 3})
    text(x + 16, y + 12, title, size=22, color=stroke)


def side(r, where):
    """The middle of one side of a rectangle."""
    x, y, w, h = r["x"], r["y"], r["width"], r["height"]
    return {"l": (x, y + h / 2), "r": (x + w, y + h / 2), "t": (x + w / 2, y), "b": (x + w / 2, y + h)}[where]


def arrow(a, sa, b, sb, label=None, via=None, color="#1e1e1e", dashed=False, both=False, lx=0, ly=-22):
    (x1, y1), (x2, y2) = side(a, sa), side(b, sb)
    pts = [(x1, y1)] + (via or []) + [(x2, y2)]
    rel = [[px - x1, py - y1] for px, py in pts]
    xs, ys = [p[0] for p in rel], [p[1] for p in rel]
    ar = base("arrow", x1, y1, max(xs) - min(xs), max(ys) - min(ys), stroke=color, roundness={"type": 2},
              strokeStyle="dashed" if dashed else "solid", points=rel, lastCommittedPoint=None,
              startBinding={"elementId": a["id"], "focus": 0, "gap": 4},
              endBinding={"elementId": b["id"], "focus": 0, "gap": 4},
              startArrowhead="arrow" if both else None, endArrowhead="arrow")
    a["boundElements"].append({"type": "arrow", "id": ar["id"]})
    b["boundElements"].append({"type": "arrow", "id": ar["id"]})
    if label:
        mx, my = pts[len(pts) // 2 - 1] if len(pts) > 2 else ((x1 + x2) / 2, (y1 + y2) / 2)
        if len(pts) > 2:
            nx, ny = pts[len(pts) // 2]
            mx, my = (mx + nx) / 2, (my + ny) / 2
        lines = label.split("\n")
        tw = max(len(line) for line in lines) * 15 * 0.56
        text(mx - tw / 2 + lx, my + ly, label, size=15, color=color, align="center", w=tw)
    return ar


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

scene = {"type": "excalidraw", "version": 2, "source": "https://excalidraw.com", "elements": elements,
         "appState": {"viewBackgroundColor": "#ffffff", "gridSize": None}, "files": {}}
json.dump(scene, open(sys.argv[1], "w"), indent=1)
