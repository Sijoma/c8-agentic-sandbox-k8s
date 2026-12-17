#!/usr/bin/env python3
"""Export a pending PR proposal from the sandbox as a GitHub Git Data API tree payload.

Reads /workspace/out/pr-request.json (or --request-file). If absent, prints {"hasPr": false}.
Otherwise inspects the git repository in repoDir, collects changed/added/deleted text files,
and prints a single JSON object to stdout for Camunda REST Connector tasks to push via
GitHub's Git Data API without any write token ever entering the sandbox.

A repository with no changes at all is a valid nothing-to-export outcome: it prints
{"hasPr": false, "reason": ...} and exits 0, like the missing-request-file path.

Exit codes: 0 on success (hasPr true) and on every nothing-to-export path (hasPr false:
no pending request file, or no uncommitted or committed branch changes); 2 on any error
(bad request, missing base branch, git failure, malformed JSON, payload size overflow,
unexpected failure), with {"hasPr": false, "error": ...} printed to stdout so callers can
distinguish "nothing to do" from "hard failure".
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


class ExportError(Exception):
    """Export failure reported as {"hasPr": false, "error": ...} with exit code 2."""


class NothingToExport(Exception):
    """The repository has no uncommitted or committed branch changes to export."""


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
            if old_path and "R" in xy:
                # Only a rename removes the source path; a copy keeps it.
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
            old_path = parts[i + 1].decode("utf-8", errors="strict")
            new_path = parts[i + 2].decode("utf-8", errors="strict")
            if code == "R":
                # Only a rename removes the source path; a copy keeps it.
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
        raise NothingToExport("no uncommitted or committed branch changes to export")

    tree: list[dict[str, object]] = []
    blobs: list[dict[str, str]] = []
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
            blobs.append({"path": rel_path, "mode": mode, "contentBase64": b64})
            summary_lines.append(f"{tag}  {rel_path} ({len(raw)} bytes, binary)")
        else:
            tree.append({"path": rel_path, "mode": mode, "type": "blob", "content": content})
            summary_lines.append(f"{tag}  {rel_path} ({len(raw)} bytes)")

    return tree, blobs, "\n".join(summary_lines)


def check_total_size(payload: dict[str, object], limit: int = MAX_TOTAL_BYTES) -> str | None:
    """Return an error string if the serialized payload exceeds limit, else None.

    Serializes exactly as main() prints it (separators=(",", ":"), utf-8), so the
    measured byte count matches what is written to stdout.
    """
    payload_str = json.dumps(payload, separators=(",", ":"))
    payload_bytes = len(payload_str.encode("utf-8"))
    if payload_bytes > limit:
        return f"exported payload is {payload_bytes} bytes, exceeding the {limit} bytes limit for inline Git Data API payload"
    return None


def export_pr_dict(req: dict) -> dict[str, object]:
    required = ["repoDir", "owner", "repo", "baseBranch", "branchName", "commitMessage", "prTitle", "prBody"]
    missing = [k for k in required if not isinstance(req.get(k), str) or not req[k].strip()]
    if missing:
        raise ValueError(f"PR request missing required string fields: {', '.join(missing)}")

    repo_dir = Path(req["repoDir"]).resolve()
    tree, blobs, diff_summary = build_tree(repo_dir, req["baseBranch"].strip())

    payload = {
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
    # Single size check per invocation, on the exact payload, before any printing
    # and before export_pr may consume the request file.
    error = check_total_size(payload)
    if error:
        raise ExportError(error)
    return payload


def export_pr(request_file: Path, consume: bool) -> dict[str, object]:
    if not request_file.exists():
        return {"hasPr": False}

    req = json.loads(request_file.read_text(encoding="utf-8"))
    # export_pr_dict runs the size check before returning, so an oversized
    # payload raises before the request file is consumed below.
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
    except NothingToExport as exc:
        print(json.dumps({"hasPr": False, "reason": str(exc)}, separators=(",", ":")))
        return 0
    except Exception as exc:  # noqa: BLE001
        print(json.dumps({"hasPr": False, "error": str(exc)}))
        return 2

    print(json.dumps(payload, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    sys.exit(main())
