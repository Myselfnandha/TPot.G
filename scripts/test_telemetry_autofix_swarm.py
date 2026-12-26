#!/usr/bin/env python3
"""Unit tests for scripts/telemetry_autofix_swarm.py (stdlib unittest)."""

from __future__ import annotations

import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import telemetry_autofix_swarm as swarm  # noqa: E402


class FakeHTTPResponse(io.BytesIO):
    def __enter__(self) -> "FakeHTTPResponse":
        return self

    def __exit__(self, *args: object) -> None:
        self.close()


class TestAutoMergeRiskPolicy(unittest.TestCase):
    def test_allows_small_single_subsystem_change(self) -> None:
        decision = swarm.evaluate_auto_merge_policy(
            ["backend/app/services/player.py", "backend/tests/test_player.py"],
            added_lines=20,
            deleted_lines=10,
            subsystem="backend",
        )
        self.assertTrue(decision.allowed, decision.reasons)
        self.assertEqual(decision.reasons, ())

    def test_allows_exact_boundary_limits(self) -> None:
        decision = swarm.evaluate_auto_merge_policy(
            ["rust_core/src/a.rs", "rust_core/src/b.rs", "rust_core/src/c.rs"],
            added_lines=100,
            deleted_lines=50,
            subsystem="rust",
        )
        self.assertTrue(decision.allowed, decision.reasons)

    def test_rejects_multi_subsystem_files(self) -> None:
        decision = swarm.evaluate_auto_merge_policy(
            ["backend/app/main.py", "frontend/src/App.tsx"],
            added_lines=5,
            deleted_lines=2,
            subsystem="backend",
        )
        self.assertFalse(decision.allowed)
        self.assertTrue(any("multi_subsystem" in r or "subsystem_mismatch" in r for r in decision.reasons))

    def test_rejects_invalid_subsystem(self) -> None:
        decision = swarm.evaluate_auto_merge_policy(
            ["backend/app/main.py"],
            added_lines=1,
            deleted_lines=1,
            subsystem="backend,frontend",
        )
        self.assertFalse(decision.allowed)
        self.assertTrue(any("invalid_or_multi_subsystem" in r for r in decision.reasons))

    def test_rejects_more_than_three_files(self) -> None:
        decision = swarm.evaluate_auto_merge_policy(
            [
                "frontend/src/a.ts",
                "frontend/src/b.ts",
                "frontend/src/c.ts",
                "frontend/src/d.ts",
            ],
            added_lines=4,
            deleted_lines=0,
            subsystem="frontend",
        )
        self.assertFalse(decision.allowed)
        self.assertTrue(any("too_many_files" in r for r in decision.reasons))

    def test_rejects_more_than_150_changed_lines(self) -> None:
        decision = swarm.evaluate_auto_merge_policy(
            ["android/app/src/main/java/com/tgpowersuite/app/Player.kt"],
            added_lines=90,
            deleted_lines=61,
            subsystem="android",
        )
        self.assertFalse(decision.allowed)
        self.assertTrue(any("too_many_changed_lines" in r for r in decision.reasons))

    def test_rejects_sensitive_paths(self) -> None:
        blocked_cases = [
            ("backend/app/auth/jwt.py", "backend"),
            ("backend/app/core/crypto.py", "backend"),
            ("backend/app/session_manager.py", "backend"),
            (".github/workflows/checks.yml", "backend"),
            ("backend/migrations/001_init.sql", "backend"),
            ("workers/telemetry/wrangler.toml", "backend"),
            ("rust_core/Cargo.lock", "rust"),
            ("frontend/package-lock.json", "frontend"),
            ("backend/secrets/api.pem", "backend"),
            ("android/app/keys/release.jks", "android"),
        ]
        for path, subsystem in blocked_cases:
            with self.subTest(path=path):
                decision = swarm.evaluate_auto_merge_policy(
                    [path],
                    added_lines=1,
                    deleted_lines=1,
                    subsystem=subsystem,
                )
                self.assertFalse(decision.allowed, f"Expected {path} to be blocked")
                self.assertTrue(any("blocked_path" in r for r in decision.reasons))

    def test_rejects_path_traversal_and_outside_repo(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for bad_path in ["../etc/passwd", "backend/../../secret.txt", "/etc/passwd", "C:\\Windows\\win.ini"]:
                with self.subTest(path=bad_path):
                    decision = swarm.evaluate_auto_merge_policy(
                        [bad_path],
                        added_lines=1,
                        deleted_lines=0,
                        subsystem="backend",
                        repo_root=root,
                    )
                    self.assertFalse(decision.allowed)
                    self.assertTrue(any("unsafe_path" in r for r in decision.reasons))

    def test_rejects_empty_file_list(self) -> None:
        decision = swarm.evaluate_auto_merge_policy([], 0, 0, "backend")
        self.assertFalse(decision.allowed)
        self.assertIn("no_changed_files", decision.reasons)


class TestSpecialistRouting(unittest.TestCase):
    def test_routes_known_platforms(self) -> None:
        self.assertEqual(swarm.route_specialist("backend").subsystem, "backend")
        self.assertEqual(swarm.route_specialist("Python/FastAPI").subsystem, "backend")
        self.assertEqual(swarm.route_specialist("rust").subsystem, "rust")
        self.assertEqual(swarm.route_specialist("frontend").subsystem, "frontend")
        self.assertEqual(swarm.route_specialist("android").subsystem, "android")
        self.assertEqual(swarm.route_specialist("androidtv").subsystem, "android")

    def test_routes_by_component_hint_when_platform_unknown(self) -> None:
        self.assertEqual(
            swarm.route_specialist("unknown", component="rust_core/src/stream.rs").subsystem,
            "rust",
        )
        self.assertEqual(
            swarm.route_specialist("unknown", component="frontend/src/App.tsx").subsystem,
            "frontend",
        )
        self.assertEqual(
            swarm.route_specialist("unknown", component="com.tgpowersuite.app.Main").subsystem,
            "android",
        )


class TestPatchParsingAndApplication(unittest.TestCase):
    def test_parses_fenced_json_patch_plan(self) -> None:
        raw = """```json
{
  "summary": "Guard against None duration",
  "subsystem": "backend",
  "files": [
    {
      "path": "backend/app/player.py",
      "search": "return duration / 1000",
      "replace": "return (duration or 0) / 1000"
    }
  ],
  "confidence": 0.92
}
```"""
        plan = swarm.parse_patch_plan(raw)
        self.assertEqual(plan.subsystem, "backend")
        self.assertEqual(len(plan.files), 1)
        self.assertAlmostEqual(plan.confidence, 0.92)

    def test_safe_exact_match_replace_and_apply(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            target = root / "backend" / "app" / "player.py"
            target.parent.mkdir(parents=True)
            target.write_text("def secs(d):\n    return d / 1000\n", encoding="utf-8")

            plan = swarm.PatchPlan(
                summary="Handle None",
                subsystem="backend",
                files=(
                    swarm.FileEdit(
                        path="backend/app/player.py",
                        search="return d / 1000",
                        replace="return (d or 0) / 1000",
                    ),
                ),
                confidence=0.9,
            )
            changes = swarm.compute_patched_contents(root, plan)
            self.assertEqual(len(changes), 1)
            self.assertEqual(changes[0].added_lines, 1)
            self.assertEqual(changes[0].deleted_lines, 1)

            swarm.apply_file_changes(changes)
            self.assertIn("return (d or 0) / 1000", target.read_text(encoding="utf-8"))

    def test_rejects_ambiguous_or_missing_search_block(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            target = root / "backend" / "app" / "dup.py"
            target.parent.mkdir(parents=True)
            target.write_text("x = 1\nx = 1\n", encoding="utf-8")

            ambiguous_plan = swarm.PatchPlan(
                summary="Dup",
                subsystem="backend",
                files=(swarm.FileEdit(path="backend/app/dup.py", search="x = 1", replace="x = 2"),),
                confidence=0.5,
            )
            with self.assertRaises(ValueError):
                swarm.compute_patched_contents(root, ambiguous_plan)

            missing_plan = swarm.PatchPlan(
                summary="Missing",
                subsystem="backend",
                files=(swarm.FileEdit(path="backend/app/dup.py", search="nope", replace="x = 2"),),
                confidence=0.5,
            )
            with self.assertRaises(ValueError):
                swarm.compute_patched_contents(root, missing_plan)


class TestWorkerClient(unittest.TestCase):
    def test_fetch_pending_issues_request_shape(self) -> None:
        captured = {}

        def fake_urlopen(req, timeout=0):
            captured["url"] = req.full_url
            captured["method"] = req.get_method()
            captured["auth"] = req.get_header("Authorization")
            body = json.dumps({"issues": [{"fingerprint": "fp-1", "platform": "backend"}]}).encode("utf-8")
            return FakeHTTPResponse(body)

        client = swarm.TelemetryWorkerClient("https://example.workers.dev/", "secret-token")
        with mock.patch("urllib.request.urlopen", side_effect=fake_urlopen):
            issues = client.fetch_pending_issues(max_issues=2)

        self.assertEqual(captured["method"], "GET")
        self.assertEqual(captured["url"], "https://example.workers.dev/v1/agent/issues?status=open&limit=2")
        self.assertEqual(captured["auth"], "Bearer secret-token")
        self.assertEqual(len(issues), 1)
        self.assertEqual(issues[0]["fingerprint"], "fp-1")

    def test_report_issue_status_request_shape(self) -> None:
        captured = {}

        def fake_urlopen(req, timeout=0):
            captured["url"] = req.full_url
            captured["method"] = req.get_method()
            captured["auth"] = req.get_header("Authorization")
            captured["body"] = json.loads(req.data.decode("utf-8"))
            return FakeHTTPResponse(b'{"ok": true}')

        client = swarm.TelemetryWorkerClient("https://example.workers.dev", "secret-token")
        with mock.patch("urllib.request.urlopen", side_effect=fake_urlopen):
            resp = client.report_issue_status(
                "fp/with slash",
                "needs_human_review",
                pr_url="https://github.com/Myselfnandha/TPot.G/pull/42",
                branch="autofix/telemetry-fp-with-slash",
                auto_merge=False,
                summary="Blocked by policy",
            )

        self.assertEqual(resp, {"ok": True})
        self.assertEqual(captured["method"], "POST")
        self.assertEqual(
            captured["url"],
            "https://example.workers.dev/v1/agent/issues/fp%2Fwith%20slash/status",
        )
        self.assertEqual(captured["auth"], "Bearer secret-token")
        self.assertEqual(captured["body"]["status"], "needs_human_review")
        self.assertFalse(captured["body"]["auto_merge"])
        self.assertEqual(captured["body"]["pr_url"], "https://github.com/Myselfnandha/TPot.G/pull/42")


if __name__ == "__main__":
    unittest.main()
