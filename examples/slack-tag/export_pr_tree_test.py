import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[2] / "images" / "dev-pi" / "export-pr-tree.py"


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
            self.assertEqual(code, 0)
            self.assertEqual(out, {"hasPr": False})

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
            self.assertEqual(code, 0)
            self.assertTrue(out["hasPr"])
            self.assertFalse(req_file.exists())

            by_path = {entry["path"]: entry for entry in out["tree"]}
            self.assertEqual(by_path["keep.txt"]["content"], "updated\n")
            self.assertEqual(by_path["keep.txt"]["mode"], "100644")
            self.assertEqual(by_path["run.sh"]["mode"], "100755")
            self.assertIsNone(by_path["delete-me.txt"]["sha"])
            self.assertIn("M  keep.txt", out["diffSummary"])
            self.assertIn("D  delete-me.txt", out["diffSummary"])

    def test_rejects_binary_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            repo.mkdir()
            init_repo(repo)
            (repo / "img.bin").write_bytes(b"\x89PNG\r\n\x1a\n\x00\x00")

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
            self.assertEqual(code, 1)
            self.assertFalse(out["hasPr"])
            self.assertIn("binary file", out["error"])


if __name__ == "__main__":
    unittest.main()
