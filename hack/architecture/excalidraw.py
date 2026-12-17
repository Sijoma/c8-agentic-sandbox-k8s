"""Helpers to write an Excalidraw scene: boxes with centred labels, zones, free text and arrows bound to boxes."""
import json
import random

FONT = 6  # Nunito, Excalidraw's "Normal" font: plain and readable; the shapes stay hand-drawn
elements = []


def reset(seed):
    """Starts a new scene; the seed keeps the hand-drawn strokes the same from run to run."""
    random.seed(seed)
    elements.clear()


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


def arrow(a, sa, b, sb, label=None, via=None, color="#1e1e1e", dashed=False, both=False, lx=0, ly=-22, start=None,
          end=None):
    """An arrow from side sa of a to side sb of b ("l", "r", "t", "b"); start and end move its ends along those sides."""
    (x1, y1), (x2, y2) = start or side(a, sa), end or side(b, sb)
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


def write(path, background="#ffffff"):
    scene = {"type": "excalidraw", "version": 2, "source": "https://excalidraw.com", "elements": elements,
             "appState": {"viewBackgroundColor": background, "gridSize": None}, "files": {}}
    with open(path, "w") as f:
        json.dump(scene, f, indent=1)
