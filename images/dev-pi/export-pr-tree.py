#!/usr/bin/env python3
"""Export a pending PR proposal from the sandbox as a GitHub Git Data API tree payload.

Reads /workspace/out/pr-request.json (or --request-file). If absent, prints {"hasPr": false}.
Otherwise inspects the git repository in repoDir, collects changed/added/deleted text files,
and prints a single JSON object to stdout for Camunda REST Connector tasks to push via
GitHub's Git Data API without any write token ever entering the sandbox.
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
from pathlib import Path

MAX_TOTAL_BYTES = 24_000  # Leave headroom under the 30,000-char sandbox protocol stdout cap.


def run_git(repo_dir: Path, *args: str) -> bytes:
    proc = subprocess.run(
        ["git", "-C", str(repo_dir), *args],
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    return proc.stdout


def parse_status_z(raw: bytes) -> list[tuple[str, str]]:
    """Parse `git status --porcelain -z` into (xy, path) entries."""
    entries: list[tuple[str, str]] = []
    parts = raw.split(b"\0")
    i = 0
    while i < len(parts):
        item = parts[i]
        if not item:
            i += 1
            continue
        xy = item[:2].decode("utf-8", errors="replace")
        path = item[3:].decode("utf-8", errors="strict")
        if xy[0] in ("R", "C") or xy[1] in ("R", "C"):
            # Rename/copy emits new path then old path in -z output.
            old_path = parts[i + 1].decode("utf-8", errors="strict") if i + 1 < len(parts) else ""
            if old_path:
                entries.append(("D ", old_path))
            entries.append(("A ", path))
            i += 2
        else:
            entries.append((xy, path))
            i += 1
    return entries


def build_tree(repo_dir: Path) -> tuple[list[dict[str, object]], str]:
    status_raw = run_git(repo_dir, "status", "--porcelain", "-z", "-uall")
    entries = parse_status_z(status_raw)
    if not entries:
        raise ValueError("repository has no uncommitted changes to export")

    tree: list[dict[str, object]] = []
    total_bytes = 0
    summary_lines: list[str] = []

    for xy, rel_path in entries:
        if "D" in xy:
            tree.append({"path": rel_path, "mode": "100644", "type": "blob", "sha": None})
            summary_lines.append(f"D  {rel_path}")
            continue

        file_path = repo_dir / rel_path
        if not file_path.is_file():
            continue

        raw = file_path.read_bytes()
        if b"\x00" in raw:
            raise ValueError(f"binary file cannot be exported via Git Data API JSON: {rel_path}")

        try:
            content = raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise ValueError(f"non-UTF-8 file cannot be exported via Git Data API JSON: {rel_path}") from exc

        total_bytes += len(raw)
        if total_bytes > MAX_TOTAL_BYTES:
            raise ValueError(
                f"exported files exceed {MAX_TOTAL_BYTES} bytes limit for inline Git Data API payload"
            )

        mode = "100755" if os.access(file_path, os.X_OK) else "100644"
        tree.append({"path": rel_path, "mode": mode, "type": "blob", "content": content})
        tag = "A" if "?" in xy or "A" in xy else "M"
        summary_lines.append(f"{tag}  {rel_path} ({len(raw)} bytes)")

    return tree, "\n".join(summary_lines)


def export_pr(request_file: Path, consume: bool) -> dict[str, object]:
    if not request_file.exists():
        return {"hasPr": False}

    req = json.loads(request_file.read_text(encoding="utf-8"))
    required = ["repoDir", "owner", "repo", "baseBranch", "branchName", "commitMessage", "prTitle", "prBody"]
    missing = [k for k in required if not isinstance(req.get(k), str) or not req[k].strip()]
    if missing:
        raise ValueError(f"pr-request.json missing required string fields: {', '.join(missing)}")

    repo_dir = Path(req["repoDir"]).resolve()
    tree, diff_summary = build_tree(repo_dir)

    if consume:
        request_file.unlink()

    return {
        "hasPr": True,
        "owner": req["owner"].strip(),
        "repo": req["repo"].strip(),
        "baseBranch": req["baseBranch"].strip(),
        "branchName": req["branchName"].strip(),
        "commitMessage": req["commitMessage"].strip(),
        "prTitle": req["prTitle"].strip(),
        "prBody": req["prBody"].strip(),
        "diffSummary": diff_summary,
        "tree": tree,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Export PR proposal as GitHub Git Data API payload")
    parser.add_argument(
        "--request-file",
        default="/workspace/out/pr-request.json",
        help="Path to the agent's PR request manifest",
    )
    parser.add_argument(
        "--consume",
        action="store_true",
        help="Delete the request file after a successful export",
    )
    args = parser.parse_args()

    try:
        payload = export_pr(Path(args.request_file), consume=args.consume)
    except Exception as exc:  # noqa: BLE001
        print(json.dumps({"hasPr": False, "error": str(exc)}))
        return 1

    print(json.dumps(payload, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    sys.exit(main())
