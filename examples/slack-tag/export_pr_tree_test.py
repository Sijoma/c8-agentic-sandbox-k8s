import importlib.util
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[2] / "images" / "dev-pi" / "export-pr-tree.py"

spec = importlib.util.spec_from_file_location("export_pr_tree", SCRIPT)
assert spec is not None and spec.loader is not None
export_pr_tree = importlib.util.module_from_spec(spec)
spec.loader.exec_module(export_pr_tree)


def run_git(repo: Path, *args: str) -> None:
    subprocess.run(["git", "-C", str(repo), *args], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)


def init_repo(repo: Path) -> None:
    run_git(repo, "init", "-b", "main")
    run_git(repo, "config", "user.email", "test@example.com")
    run_git(repo, "config", "user.name", "Test")
    (repo / "keep.txt").write_text("hello\n", encoding="utf-8")
    (repo / "delete-me.txt").write_text("bye\n", encoding="utf-8")
    run_git(repo, "add", ".")
    run_git(repo, "commit", "-m", "initial")


def run_export(request_file: Path, *extra: str) -> tuple[int, dict]:
    proc = subprocess.run(
        ["python3", str(SCRIPT), "--request-file", str(request_file), *extra],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    return proc.returncode, json.loads(proc.stdout)


class ExportPrTreeTest(unittest.TestCase):
    def test_missing_request_file_returns_has_pr_false(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            code, out = run_export(Path(tmp) / "missing.json")
            self.assertEqual(code, 0, msg=f"unexpected exit: {out}")
            self.assertEqual(out, {"hasPr": False})

    def test_check_total_size_returns_none_within_limit(self) -> None:
        self.assertIsNone(export_pr_tree.check_total_size({"hasPr": False}, limit=10_000))

    def test_check_total_size_returns_error_string_over_limit(self) -> None:
        payload = {"hasPr": True, "content": "x" * 100}
        err = export_pr_tree.check_total_size(payload, limit=10)
        self.assertIsNotNone(err)
        assert err is not None
        self.assertIn("exceeding the 10 bytes limit", err)

    def test_exports_modified_added_deleted_and_executable_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            repo.mkdir()
            init_repo(repo)

            (repo / "keep.txt").write_text("updated\n", encoding="utf-8")
            (repo / "delete-me.txt").unlink()
            script = repo / "run.sh"
            script.write_text("#!/bin/sh\necho ok\n", encoding="utf-8")
            os.chmod(script, 0o755)

            req_file = root / "pr-request.json"
            req_file.write_text(
                json.dumps(
                    {
                        "repoDir": str(repo),
                        "owner": "acme",
                        "repo": "demo",
                        "baseBranch": "main",
                        "branchName": "bot/fix-1",
                        "commitMessage": "Fix greeting",
                        "prTitle": "Fix greeting",
                        "prBody": "Automated fix from Slack thread.",
                    }
                ),
                encoding="utf-8",
            )

            code, out = run_export(req_file, "--consume")
            self.assertEqual(code, 0, msg=f"unexpected exit: {out}")
            self.assertTrue(out["hasPr"])
            self.assertFalse(req_file.exists())

            by_path = {entry["path"]: entry for entry in out["tree"]}
            self.assertEqual(by_path["keep.txt"]["content"], "updated\n")
            self.assertEqual(by_path["keep.txt"]["mode"], "100644")
            self.assertEqual(by_path["run.sh"]["mode"], "100755")
            self.assertIsNone(by_path["delete-me.txt"]["sha"])
            self.assertIn("M  keep.txt", out["diffSummary"])
            self.assertIn("D  delete-me.txt", out["diffSummary"])

    def test_parse_status_z_rename_emits_delete_and_add(self) -> None:
        entries = export_pr_tree.parse_status_z(b"R  new.txt\0old.txt\0")
        self.assertEqual(entries, [("D ", "old.txt"), ("A ", "new.txt")])

    def test_parse_status_z_copy_emits_add_only(self) -> None:
        entries = export_pr_tree.parse_status_z(b"C  copy.txt\0original.txt\0")
        self.assertEqual(entries, [("A ", "copy.txt")])

    def test_parse_diff_name_status_z_rename_emits_delete_and_add(self) -> None:
        entries = export_pr_tree.parse_diff_name_status_z(b"R100\0old.txt\0new.txt\0")
        self.assertEqual(entries, [("D ", "old.txt"), ("A ", "new.txt")])

    def test_parse_diff_name_status_z_copy_emits_add_only(self) -> None:
        entries = export_pr_tree.parse_diff_name_status_z(b"C100\0original.txt\0copy.txt\0")
        self.assertEqual(entries, [("A ", "copy.txt")])

    def test_clean_repo_no_changes_exits_zero_with_has_pr_false(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            repo.mkdir()
            init_repo(repo)  # clean worktree, HEAD == main, no diff vs base

            req_file = root / "pr-request.json"
            req_file.write_text(
                json.dumps(
                    {
                        "repoDir": str(repo),
                        "owner": "acme",
                        "repo": "demo",
                        "baseBranch": "main",
                        "branchName": "bot/noop",
                        "commitMessage": "noop",
                        "prTitle": "noop",
                        "prBody": "Body",
                    }
                ),
                encoding="utf-8",
            )

            code, out = run_export(req_file)
            self.assertEqual(code, 0, msg=f"unexpected exit: {out}")
            self.assertFalse(out["hasPr"])
            self.assertIn("reason", out)
            self.assertNotIn("error", out)
            # Nothing to export must not consume the request file.
            self.assertTrue(req_file.exists())

    def test_exports_binary_file_as_base64_blob(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            repo.mkdir()
            init_repo(repo)
            raw = b"\x89PNG\r\n\x1a\n\x00\x00"
            (repo / "img.png").write_bytes(raw)

            req_file = root / "pr-request.json"
            req_file.write_text(
                json.dumps(
                    {
                        "repoDir": str(repo),
                        "owner": "acme",
                        "repo": "demo",
                        "baseBranch": "main",
                        "branchName": "bot/bin",
                        "commitMessage": "Add binary",
                        "prTitle": "Add binary",
                        "prBody": "Body",
                    }
                ),
                encoding="utf-8",
            )

            code, out = run_export(req_file)
            self.assertEqual(code, 0, msg=f"unexpected exit: {out}")
            self.assertTrue(out["hasPr"])
            self.assertEqual(len(out["blobs"]), 1)
            self.assertEqual(out["blobs"][0]["path"], "img.png")
            self.assertIn("binary", out["diffSummary"])

    def test_exports_committed_branch_changes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            repo.mkdir()
            init_repo(repo)
            run_git(repo, "checkout", "-b", "feature-x")
            (repo / "keep.txt").write_text("committed\n", encoding="utf-8")
            run_git(repo, "add", "keep.txt")
            run_git(repo, "commit", "-m", "feat")

            req_file = root / "pr-request.json"
            req_file.write_text(
                json.dumps(
                    {
                        "repoDir": str(repo),
                        "owner": "acme",
                        "repo": "demo",
                        "baseBranch": "main",
                        "branchName": "feature-x",
                        "commitMessage": "feat",
                        "prTitle": "feat",
                        "prBody": "Body",
                    }
                ),
                encoding="utf-8",
            )

            code, out = run_export(req_file)
            self.assertEqual(code, 0, msg=f"unexpected exit: {out}")
            self.assertTrue(out["hasPr"])
            self.assertEqual(out["tree"][0]["path"], "keep.txt")
            self.assertEqual(out["tree"][0]["content"], "committed\n")

    def test_exports_via_cli_flags_without_request_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            init_repo(repo)
            (repo / "keep.txt").write_text("cli-flag\n", encoding="utf-8")

            proc = subprocess.run(
                [
                    "python3",
                    str(SCRIPT),
                    "--repo-dir",
                    str(repo),
                    "--owner",
                    "acme",
                    "--repo",
                    "demo",
                    "--base-branch",
                    "main",
                    "--branch-name",
                    "bot/cli",
                    "--commit-message",
                    "CLI commit",
                    "--pr-title",
                    "CLI PR",
                    "--pr-body",
                    "Opened from CLI flags",
                ],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            self.assertEqual(proc.returncode, 0)
            out = json.loads(proc.stdout)
            self.assertTrue(out["hasPr"])
            self.assertEqual(out["owner"], "acme")
            self.assertEqual(out["tree"][0]["content"], "cli-flag\n")


if __name__ == "__main__":
    unittest.main()
