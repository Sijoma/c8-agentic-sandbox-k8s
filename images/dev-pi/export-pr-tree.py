#!/usr/bin/env python3
"""Export a pending PR proposal from the sandbox as a GitHub Git Data API tree payload.

Reads /workspace/out/pr-request.json (or --request-file). If absent, prints {"hasPr": false}.
Otherwise inspects the git repository in repoDir, collects changed/added/deleted text files,
and prints a single JSON object to stdout for Camunda REST Connector tasks to push via
GitHub's Git Data API without any write token ever entering the sandbox.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import subprocess
import sys
from pathlib import Path

MAX_TOTAL_BYTES = 24_000  # Leave headroom under the 30,000-char sandbox protocol stdout cap.


def run_git(repo_dir: Path, *args: str) -> bytes:
    """Run a git command in *repo_dir* and return its stdout; raises on a non-zero exit."""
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


def parse_diff_name_status_z(raw: bytes) -> list[tuple[str, str]]:
    """Parse `git diff --name-status -z <base>...HEAD` into (xy, path) entries."""
    entries: list[tuple[str, str]] = []
    parts = [p for p in raw.split(b"\0") if p]
    i = 0
    while i < len(parts):
        status = parts[i].decode("utf-8", errors="replace")
        code = status[:1]
        if code in ("R", "C") and i + 2 < len(parts):
            # Rename/copy emits status, new path then old path in -z output.
            old_path = parts[i + 1].decode("utf-8", errors="strict")
            new_path = parts[i + 2].decode("utf-8", errors="strict")
            entries.append(("D ", old_path))
            entries.append(("A ", new_path))
            i += 3
        elif i + 1 < len(parts):
            path = parts[i + 1].decode("utf-8", errors="strict")
            entries.append((code + " ", path))
            i += 2
        else:
            break
    return entries


def build_tree(repo_dir: Path, base_branch: str = "main") -> tuple[list[dict[str, object]], list[dict[str, str]], str]:
    status_raw = run_git(repo_dir, "status", "--porcelain", "-z", "-uall")
    entries = parse_status_z(status_raw)
    if not entries:
        # Fall back to commits made on a local branch ahead of base_branch.
        for ref in (f"origin/{base_branch}", base_branch):
            try:
                diff_raw = run_git(repo_dir, "diff", "--name-status", "-z", f"{ref}...HEAD")
                entries = parse_diff_name_status_z(diff_raw)
                if entries:
                    break
            except subprocess.CalledProcessError:
                continue
    if not entries:
        raise ValueError("repository has no uncommitted or committed branch changes to export")

    tree: list[dict[str, object]] = []
    blobs: list[dict[str, str]] = []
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
        mode = "100755" if os.access(file_path, os.X_OK) else "100644"
        tag = "A" if "?" in xy or "A" in xy else "M"

        is_binary = b"\x00" in raw
        content: str | None = None
        if not is_binary:
            try:
                content = raw.decode("utf-8")
            except UnicodeDecodeError:
                is_binary = True

        if is_binary:
            b64 = base64.b64encode(raw).decode("ascii")
            total_bytes += len(b64)
            if total_bytes > MAX_TOTAL_BYTES:
                raise ValueError(
                    f"exported files exceed {MAX_TOTAL_BYTES} bytes limit for inline Git Data API payload"
                )
            blobs.append({"path": rel_path, "mode": mode, "contentBase64": b64})
            summary_lines.append(f"{tag}  {rel_path} ({len(raw)} bytes, binary)")
        else:
            total_bytes += len(raw)
            if total_bytes > MAX_TOTAL_BYTES:
                raise ValueError(
                    f"exported files exceed {MAX_TOTAL_BYTES} bytes limit for inline Git Data API payload"
                )
            tree.append({"path": rel_path, "mode": mode, "type": "blob", "content": content})
            summary_lines.append(f"{tag}  {rel_path} ({len(raw)} bytes)")

    return tree, blobs, "\n".join(summary_lines)


def export_pr_dict(req: dict[str, object]) -> dict[str, object]:
    """Validate a PR request manifest and build the export payload for it."""
    required = ["repoDir", "owner", "repo", "baseBranch", "branchName", "commitMessage", "prTitle", "prBody"]
    missing = [k for k in required if not isinstance(req.get(k), str) or not req[k].strip()]
    if missing:
        raise ValueError(f"PR request missing required string fields: {', '.join(missing)}")

    repo_dir = Path(req["repoDir"]).resolve()
    tree, blobs, diff_summary = build_tree(repo_dir, req["baseBranch"].strip())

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
        "blobs": blobs,
    }


def export_pr(request_file: Path, consume: bool) -> dict[str, object]:
    if not request_file.exists():
        return {"hasPr": False}

    try:
        req = json.loads(request_file.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        raise ValueError(f"invalid JSON in {request_file}: {exc}") from exc
    if not isinstance(req, dict):
        raise ValueError(f"invalid PR request in {request_file}: expected a JSON object")
    payload = export_pr_dict(req)
    if consume:
        request_file.unlink()
    return payload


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
    parser.add_argument("--repo-dir")
    parser.add_argument("--owner")
    parser.add_argument("--repo")
    parser.add_argument("--base-branch", default="main")
    parser.add_argument("--branch-name")
    parser.add_argument("--commit-message")
    parser.add_argument("--pr-title")
    parser.add_argument("--pr-body")
    args = parser.parse_args()

    try:
        if args.repo_dir:
            payload = export_pr_dict(
                {
                    "repoDir": args.repo_dir,
                    "owner": args.owner or "",
                    "repo": args.repo or "",
                    "baseBranch": args.base_branch or "main",
                    "branchName": args.branch_name or "",
                    "commitMessage": args.commit_message or args.pr_title or "",
                    "prTitle": args.pr_title or "",
                    "prBody": args.pr_body or "",
                }
            )
        else:
            payload = export_pr(Path(args.request_file), consume=args.consume)
    except Exception as exc:  # noqa: BLE001
        print(json.dumps({"hasPr": False, "error": str(exc)}))
        return 1

    print(json.dumps(payload, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    sys.exit(main())
