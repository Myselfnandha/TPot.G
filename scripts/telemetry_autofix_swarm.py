#!/usr/bin/env python3
"""Telemetry Autofix Swarm Orchestrator (stdlib only).

Pulls pending anonymized error groups from the TPot.G telemetry Cloudflare
Worker, routes each issue to a platform specialist fixer prompt, verifies the
proposed patch with an independent verifier pass via GitHub Models API, applies
validated edits on a dedicated branch, enforces a strict auto-merge risk guard,
opens a PR via the GitHub CLI, and reports status back to the Worker.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass, field
import difflib
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
from typing import Any
import urllib.error
import urllib.parse
import urllib.request

DEFAULT_TELEMETRY_ENDPOINT = "https://tpotg-telemetry.nandhaalagesan.workers.dev"
DEFAULT_MODELS_ENDPOINT = "https://models.github.ai/inference/chat/completions"
DEFAULT_MODELS_MODEL = "openai/gpt-4o-mini"
DEFAULT_MAX_ISSUES = 3
MAX_AUTO_MERGE_FILES = 3
MAX_AUTO_MERGE_CHANGED_LINES = 150

VALID_SUBSYSTEMS = frozenset({"backend", "rust", "frontend", "android"})

SUBSYSTEM_PREFIXES: dict[str, tuple[str, ...]] = {
    "backend": ("backend/",),
    "rust": ("rust_core/",),
    "frontend": ("frontend/",),
    "android": ("android/",),
}

# Patterns that unconditionally block auto-merge when matched against a repo-relative POSIX path.
BLOCKED_PATH_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("auth", re.compile(r"(?:^|[/._-])o?auth(?:[/._-]|$)", re.IGNORECASE)),
    ("crypto", re.compile(r"(?:^|[/._-])(?:crypto|cryptography|encrypt(?:ion)?|cipher)(?:[/._-]|$)", re.IGNORECASE)),
    ("session", re.compile(r"(?:^|[/._-])sessions?(?:[/._-]|$)", re.IGNORECASE)),
    ("workflow", re.compile(r"(?:^|/)\.github/workflows(?:/|$)", re.IGNORECASE)),
    ("github-config", re.compile(r"(?:^|/)\.github(?:/|$)", re.IGNORECASE)),
    ("migrations", re.compile(r"(?:^|[/._-])(?:migrations?|alembic)(?:[/._-]|$)", re.IGNORECASE)),
    ("wrangler.toml", re.compile(r"(?:^|/)wrangler\.toml$", re.IGNORECASE)),
    ("Cargo.lock", re.compile(r"(?:^|/)Cargo\.lock$", re.IGNORECASE)),
    ("package-lock.json", re.compile(r"(?:^|/)package-lock\.json$", re.IGNORECASE)),
    (
        "secrets/keys",
        re.compile(
            r"(?:^|/)(?:secrets?|keys?)(?:/|$)"
            r"|(?:^|[/._-])(?:secrets?|private[_-]?key|keystore|credentials?)(?:[/._-]|$)"
            r"|\.(?:pem|key|p12|pfx|jks|env)$"
            r"|(?:^|/)\.env(?:\.|$)",
            re.IGNORECASE,
        ),
    ),
)

CODE_FENCE_RE = re.compile(r"^```(?:json)?\s*\n(.*?)\n```\s*$", re.DOTALL | re.IGNORECASE)
SAFE_SLUG_RE = re.compile(r"[^a-zA-Z0-9._-]+")
DRIVE_LETTER_RE = re.compile(r"^[A-Za-z]:")


@dataclass(frozen=True)
class SpecialistSpec:
    subsystem: str
    display_name: str
    language: str
    system_prompt: str


@dataclass(frozen=True)
class FileEdit:
    path: str
    search: str
    replace: str


@dataclass(frozen=True)
class PatchPlan:
    summary: str
    subsystem: str
    files: tuple[FileEdit, ...]
    confidence: float


@dataclass(frozen=True)
class FileChange:
    rel_path: str
    abs_path: Path
    original: str
    updated: str
    added_lines: int
    deleted_lines: int
    diff: str


@dataclass(frozen=True)
class VerifierVerdict:
    approved: bool
    privacy_safe: bool
    risk: str
    reason: str


@dataclass(frozen=True)
class PolicyDecision:
    allowed: bool
    reasons: tuple[str, ...] = field(default_factory=tuple)

    def to_dict(self) -> dict[str, Any]:
        return {"allowed": self.allowed, "reasons": list(self.reasons)}


SPECIALISTS: dict[str, SpecialistSpec] = {
    "backend": SpecialistSpec(
        subsystem="backend",
        display_name="Backend Specialist (Python/FastAPI)",
        language="Python / FastAPI",
        system_prompt=(
            "You are a senior Python/FastAPI backend specialist fixing an anonymized "
            "production telemetry error in TPot.G. Keep changes minimal, localized to "
            "`backend/`, preserve privacy scrubbing, never weaken auth/crypto/session "
            "checks, and return ONLY valid JSON matching the requested schema."
        ),
    ),
    "rust": SpecialistSpec(
        subsystem="rust",
        display_name="Rust Core Specialist",
        language="Rust",
        system_prompt=(
            "You are a senior Rust systems specialist fixing an anonymized production "
            "telemetry error in TPot.G `rust_core/`. Avoid unsafe code, keep changes "
            "minimal, never touch Cargo.lock unless strictly required, preserve error "
            "redaction, and return ONLY valid JSON matching the requested schema."
        ),
    ),
    "frontend": SpecialistSpec(
        subsystem="frontend",
        display_name="Frontend Specialist (React/TypeScript)",
        language="React / TypeScript",
        system_prompt=(
            "You are a senior React/TypeScript specialist fixing an anonymized production "
            "telemetry error in TPot.G `frontend/`. Maintain strict TypeScript safety, "
            "never log PII or tokens, keep changes minimal, and return ONLY valid JSON "
            "matching the requested schema."
        ),
    ),
    "android": SpecialistSpec(
        subsystem="android",
        display_name="Android Specialist (Kotlin/Android TV)",
        language="Kotlin / Android TV",
        system_prompt=(
            "You are a senior Kotlin/Android TV specialist fixing an anonymized production "
            "telemetry error in TPot.G `android/`. Preserve lifecycle and thread safety, "
            "never leak tokens/paths/IDs in telemetry, keep changes minimal, and return "
            "ONLY valid JSON matching the requested schema."
        ),
    ),
}

VERIFIER_SYSTEM_PROMPT = (
    "You are an independent code review verifier for automated telemetry fixes. "
    "Inspect the proposed unified diff for: (1) correctness and minimal blast radius, "
    "(2) privacy/security safety (no leaking tokens, PII, paths, or weakening auth/crypto), "
    "and (3) regression risk. Respond ONLY with valid JSON: "
    '{"approved": true|false, "privacy_safe": true|false, '
    '"risk": "low"|"medium"|"high", "reason": "..."}'
)


def route_specialist(platform: str, component: str = "", message: str = "") -> SpecialistSpec:
    """Route a telemetry issue to the appropriate platform specialist."""
    norm = (platform or "").strip().lower()
    if norm in {"backend", "python", "fastapi", "api", "server"}:
        return SPECIALISTS["backend"]
    if norm in {"rust", "rust_core", "cargo", "core"}:
        return SPECIALISTS["rust"]
    if norm in {"frontend", "web", "react", "typescript", "ts", "ui"}:
        return SPECIALISTS["frontend"]
    if norm in {"android", "androidtv", "android_tv", "kotlin", "tv"}:
        return SPECIALISTS["android"]

    hint = f"{component} {message}".lower()
    if "rust_core/" in hint or ".rs" in hint or "panic" in hint and "tokio" in hint:
        return SPECIALISTS["rust"]
    if "frontend/" in hint or ".tsx" in hint or ".ts" in hint or "react" in hint:
        return SPECIALISTS["frontend"]
    if "android/" in hint or ".kt" in hint or "com.tgpowersuite" in hint:
        return SPECIALISTS["android"]
    return SPECIALISTS["backend"]


def sanitize_fingerprint_slug(fingerprint: str) -> str:
    slug = SAFE_SLUG_RE.sub("-", (fingerprint or "issue").strip().lower()).strip("-._")
    return slug[:64] or "issue"


def _strip_json_fences(raw_text: str) -> str:
    text = raw_text.strip()
    match = CODE_FENCE_RE.match(text)
    if match:
        return match.group(1).strip()
    return text


def _normalize_repo_rel_path(raw_path: str) -> str:
    """Validate and normalize a repo-relative POSIX path without touching disk."""
    if not isinstance(raw_path, str):
        raise ValueError("File path must be a string")
    if "\x00" in raw_path:
        raise ValueError("File path contains null byte")
    text = raw_path.strip().replace("\\", "/")
    if not text:
        raise ValueError("File path is empty")
    if text.startswith("/") or DRIVE_LETTER_RE.match(text):
        raise ValueError(f"Absolute path not allowed: {raw_path!r}")

    pure = PurePosixPath(text)
    if pure.is_absolute():
        raise ValueError(f"Absolute path not allowed: {raw_path!r}")
    if ".." in pure.parts:
        raise ValueError(f"Path traversal not allowed: {raw_path!r}")

    normalized = pure.as_posix()
    if normalized in {"", "."}:
        raise ValueError(f"Invalid repository path: {raw_path!r}")
    return normalized


def resolve_repo_path(repo_root: Path, rel_path: str) -> Path:
    """Resolve a validated relative path strictly inside repo_root."""
    normalized = _normalize_repo_rel_path(rel_path)
    root_resolved = repo_root.resolve()
    candidate = (root_resolved / normalized).resolve()
    try:
        candidate.relative_to(root_resolved)
    except ValueError as exc:
        raise ValueError(f"Path escapes repository root: {rel_path!r}") from exc
    return candidate


def _infer_subsystem(rel_path: str) -> str | None:
    lower = rel_path.lower()
    for subsystem, prefixes in SUBSYSTEM_PREFIXES.items():
        if any(lower.startswith(prefix) for prefix in prefixes):
            return subsystem
    return None


def evaluate_auto_merge_policy(
    changed_files: list[str],
    added_lines: int,
    deleted_lines: int,
    subsystem: str,
    repo_root: Path | None = None,
) -> PolicyDecision:
    """Hard fail-closed auto-merge risk guard.

    Auto-merge is permitted ONLY when ALL of the following hold:
    - Single valid subsystem only (backend, rust, frontend, or android), and
      every changed file belongs strictly to that subsystem.
    - 1 <= len(changed_files) <= 3.
    - 0 <= added_lines, 0 <= deleted_lines, added_lines + deleted_lines <= 150.
    - No path traversal or paths outside repo root.
    - No path touching auth, crypto, session, .github/workflows, migrations,
      wrangler.toml, Cargo.lock, package-lock.json, or secrets/keys.
    """
    reasons: list[str] = []

    norm_subsystem = (subsystem or "").strip().lower()
    if norm_subsystem not in VALID_SUBSYSTEMS:
        reasons.append(f"invalid_or_multi_subsystem:{subsystem!r}")

    if not changed_files:
        reasons.append("no_changed_files")
    elif len(changed_files) > MAX_AUTO_MERGE_FILES:
        reasons.append(f"too_many_files:{len(changed_files)}>{MAX_AUTO_MERGE_FILES}")

    if added_lines < 0 or deleted_lines < 0:
        reasons.append("negative_line_counts")
    total_changed = added_lines + deleted_lines
    if total_changed > MAX_AUTO_MERGE_CHANGED_LINES:
        reasons.append(f"too_many_changed_lines:{total_changed}>{MAX_AUTO_MERGE_CHANGED_LINES}")

    seen_subsystems: set[str] = set()
    for raw_path in changed_files:
        try:
            rel_path = _normalize_repo_rel_path(raw_path)
            if repo_root is not None:
                resolve_repo_path(repo_root, rel_path)
        except ValueError as exc:
            reasons.append(f"unsafe_path:{raw_path!r}:{exc}")
            continue

        file_subsystem = _infer_subsystem(rel_path)
        if file_subsystem is None:
            reasons.append(f"unrecognized_subsystem_path:{rel_path}")
        else:
            seen_subsystems.add(file_subsystem)
            if norm_subsystem in VALID_SUBSYSTEMS and file_subsystem != norm_subsystem:
                reasons.append(f"subsystem_mismatch:{rel_path} ({file_subsystem} != {norm_subsystem})")

        for rule_name, pattern in BLOCKED_PATH_PATTERNS:
            if pattern.search(rel_path):
                reasons.append(f"blocked_path:{rule_name}:{rel_path}")

    if len(seen_subsystems) > 1:
        reasons.append(f"multi_subsystem:{','.join(sorted(seen_subsystems))}")

    return PolicyDecision(allowed=len(reasons) == 0, reasons=tuple(reasons))


def parse_patch_plan(raw_text: str) -> PatchPlan:
    """Parse and strictly validate a Specialist Fixer JSON patch plan."""
    cleaned = _strip_json_fences(raw_text)
    data = json.loads(cleaned)
    if not isinstance(data, dict):
        raise ValueError("Patch plan must be a JSON object")

    summary = data.get("summary")
    subsystem = data.get("subsystem")
    files = data.get("files")
    confidence = data.get("confidence", 0.0)

    if not isinstance(summary, str) or not summary.strip():
        raise ValueError("Patch plan 'summary' must be a non-empty string")
    if not isinstance(subsystem, str) or subsystem.strip().lower() not in VALID_SUBSYSTEMS:
        raise ValueError(f"Patch plan 'subsystem' must be one of {sorted(VALID_SUBSYSTEMS)}")
    if not isinstance(files, list) or not files:
        raise ValueError("Patch plan 'files' must be a non-empty list")
    if not isinstance(confidence, (int, float)) or isinstance(confidence, bool):
        raise ValueError("Patch plan 'confidence' must be a number")
    if not (0.0 <= float(confidence) <= 1.0):
        raise ValueError("Patch plan 'confidence' must be between 0.0 and 1.0")

    parsed_files: list[FileEdit] = []
    for idx, entry in enumerate(files):
        if not isinstance(entry, dict):
            raise ValueError(f"files[{idx}] must be an object")
        path = entry.get("path")
        search = entry.get("search")
        replace = entry.get("replace")
        if not isinstance(path, str) or not isinstance(search, str) or not isinstance(replace, str):
            raise ValueError(f"files[{idx}] must contain string fields: path, search, replace")
        normalized_path = _normalize_repo_rel_path(path)
        if not search:
            raise ValueError(f"files[{idx}].search must be non-empty")
        parsed_files.append(FileEdit(path=normalized_path, search=search, replace=replace))

    return PatchPlan(
        summary=summary.strip(),
        subsystem=subsystem.strip().lower(),
        files=tuple(parsed_files),
        confidence=float(confidence),
    )


def parse_verifier_verdict(raw_text: str) -> VerifierVerdict:
    """Parse and validate an Independent Verifier JSON verdict."""
    cleaned = _strip_json_fences(raw_text)
    data = json.loads(cleaned)
    if not isinstance(data, dict):
        raise ValueError("Verifier verdict must be a JSON object")

    approved = data.get("approved")
    privacy_safe = data.get("privacy_safe")
    risk = data.get("risk", "high")
    reason = data.get("reason", "")

    if not isinstance(approved, bool):
        raise ValueError("Verifier verdict 'approved' must be a boolean")
    if not isinstance(privacy_safe, bool):
        raise ValueError("Verifier verdict 'privacy_safe' must be a boolean")
    if not isinstance(risk, str) or risk.strip().lower() not in {"low", "medium", "high"}:
        raise ValueError("Verifier verdict 'risk' must be 'low', 'medium', or 'high'")
    if not isinstance(reason, str):
        raise ValueError("Verifier verdict 'reason' must be a string")

    return VerifierVerdict(
        approved=approved,
        privacy_safe=privacy_safe,
        risk=risk.strip().lower(),
        reason=reason.strip(),
    )


def _count_diff_lines(original: str, updated: str, rel_path: str) -> tuple[int, int, str]:
    diff_lines = list(
        difflib.unified_diff(
            original.splitlines(keepends=True),
            updated.splitlines(keepends=True),
            fromfile=f"a/{rel_path}",
            tofile=f"b/{rel_path}",
        )
    )
    added = 0
    deleted = 0
    for line in diff_lines:
        if line.startswith("+++") or line.startswith("---"):
            continue
        if line.startswith("+"):
            added += 1
        elif line.startswith("-"):
            deleted += 1
    return added, deleted, "".join(diff_lines)


def compute_patched_contents(repo_root: Path, plan: PatchPlan) -> list[FileChange]:
    """Validate safe exact-match replacements without mutating files on disk."""
    changes_by_path: dict[str, tuple[Path, str, str]] = {}

    for edit in plan.files:
        abs_path = resolve_repo_path(repo_root, edit.path)
        if not abs_path.is_file():
            raise FileNotFoundError(f"Target file does not exist: {edit.path}")

        if edit.path in changes_by_path:
            _, original, current = changes_by_path[edit.path]
        else:
            original = abs_path.read_text(encoding="utf-8")
            current = original

        count = current.count(edit.search)
        if count == 0:
            raise ValueError(f"Search block not found in {edit.path}")
        if count > 1:
            raise ValueError(f"Search block is ambiguous ({count} matches) in {edit.path}")

        updated = current.replace(edit.search, edit.replace, 1)
        changes_by_path[edit.path] = (abs_path, original, updated)

    results: list[FileChange] = []
    for rel_path, (abs_path, original, updated) in changes_by_path.items():
        if original == updated:
            continue
        added, deleted, diff = _count_diff_lines(original, updated, rel_path)
        results.append(
            FileChange(
                rel_path=rel_path,
                abs_path=abs_path,
                original=original,
                updated=updated,
                added_lines=added,
                deleted_lines=deleted,
                diff=diff,
            )
        )
    if not results:
        raise ValueError("Patch plan produced no effective changes")
    return results


def apply_file_changes(changes: list[FileChange]) -> None:
    """Write validated file changes to disk."""
    for change in changes:
        change.abs_path.write_text(change.updated, encoding="utf-8")


def _http_json_request(
    url: str,
    *,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    payload: dict[str, Any] | None = None,
    timeout: float = 30.0,
) -> Any:
    req_headers = {"Accept": "application/json", **(headers or {})}
    data: bytes | None = None
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        req_headers.setdefault("Content-Type", "application/json")

    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8")
        return json.loads(raw) if raw.strip() else {}


class TelemetryWorkerClient:
    """Stdlib client for the TPot.G telemetry Cloudflare Worker agent API."""

    def __init__(self, endpoint: str, admin_token: str, *, timeout: float = 30.0) -> None:
        self.endpoint = endpoint.rstrip("/")
        self.admin_token = admin_token
        self.timeout = timeout

    def _auth_headers(self) -> dict[str, str]:
        return {"Authorization": f"Bearer {self.admin_token}"}

    def fetch_pending_issues(self, max_issues: int = DEFAULT_MAX_ISSUES) -> list[dict[str, Any]]:
        limit = max(1, int(max_issues))
        query = urllib.parse.urlencode({"status": "open", "limit": str(limit)})
        url = f"{self.endpoint}/v1/agent/issues?{query}"
        body = _http_json_request(url, method="GET", headers=self._auth_headers(), timeout=self.timeout)
        if isinstance(body, list):
            return [item for item in body if isinstance(item, dict)][:limit]
        if isinstance(body, dict):
            for key in ("issues", "items", "data"):
                val = body.get(key)
                if isinstance(val, list):
                    return [item for item in val if isinstance(item, dict)][:limit]
        raise ValueError(f"Unexpected Worker issues response shape: {type(body).__name__}")

    def report_issue_status(
        self,
        fingerprint: str,
        status: str,
        *,
        pr_url: str | None = None,
        branch: str | None = None,
        auto_merge: bool = False,
        summary: str | None = None,
        error: str | None = None,
    ) -> dict[str, Any]:
        encoded_fp = urllib.parse.quote(fingerprint, safe="")
        url = f"{self.endpoint}/v1/agent/issues/{encoded_fp}/status"
        payload: dict[str, Any] = {
            "status": status,
            "auto_merge": bool(auto_merge),
        }
        if pr_url is not None:
            payload["pr_url"] = pr_url
        if branch is not None:
            payload["branch"] = branch
        if summary is not None:
            payload["summary"] = summary[:500]
        if error is not None:
            payload["error"] = error[:500]
        result = _http_json_request(
            url,
            method="POST",
            headers=self._auth_headers(),
            payload=payload,
            timeout=self.timeout,
        )
        return result if isinstance(result, dict) else {"ok": True}


class GitHubModelsClient:
    """Stdlib chat-completions client targeting the GitHub Models API."""

    def __init__(
        self,
        token: str,
        *,
        endpoint: str = DEFAULT_MODELS_ENDPOINT,
        model: str = DEFAULT_MODELS_MODEL,
        timeout: float = 60.0,
    ) -> None:
        self.token = token
        self.endpoint = endpoint
        self.model = model
        self.timeout = timeout

    def complete(self, system_prompt: str, user_prompt: str, *, temperature: float = 0.1) -> str:
        payload = {
            "model": self.model,
            "temperature": temperature,
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_prompt},
            ],
        }
        headers = {
            "Authorization": f"Bearer {self.token}",
            "X-GitHub-Api-Version": "2022-11-28",
        }
        resp = _http_json_request(
            self.endpoint,
            method="POST",
            headers=headers,
            payload=payload,
            timeout=self.timeout,
        )
        choices = resp.get("choices") if isinstance(resp, dict) else None
        if not isinstance(choices, list) or not choices:
            raise ValueError("GitHub Models API returned no choices")
        content = choices[0].get("message", {}).get("content", "")
        if not isinstance(content, str) or not content.strip():
            raise ValueError("GitHub Models API returned empty message content")
        return content


def _run_cmd(cmd: list[str], *, cwd: Path, check: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, cwd=str(cwd), text=True, capture_output=True, check=check)


def _run_targeted_check(repo_root: Path, subsystem: str, changed_files: list[str]) -> tuple[bool, str]:
    """Run a fast, targeted local check for the modified subsystem."""
    if subsystem == "backend":
        py_files = [p for p in changed_files if p.endswith(".py")]
        if not py_files:
            return True, "No Python files to compile-check."
        proc = _run_cmd([sys.executable, "-m", "py_compile", *py_files], cwd=repo_root, check=False)
        return proc.returncode == 0, (proc.stdout + proc.stderr).strip() or "py_compile passed"

    if subsystem == "rust":
        proc = _run_cmd(["cargo", "check"], cwd=repo_root / "rust_core", check=False)
        return proc.returncode == 0, (proc.stdout + proc.stderr).strip()[-1000:] or "cargo check passed"

    if subsystem == "frontend":
        tsc = repo_root / "frontend" / "node_modules" / ".bin" / "tsc"
        if tsc.exists():
            proc = _run_cmd([str(tsc), "-b", "--noEmit"], cwd=repo_root / "frontend", check=False)
            return proc.returncode == 0, (proc.stdout + proc.stderr).strip()[-1000:] or "tsc passed"
        return True, "frontend/node_modules/.bin/tsc not installed; skipping local check."

    if subsystem == "android":
        gradlew = repo_root / "android" / "gradlew"
        if gradlew.exists():
            proc = _run_cmd([str(gradlew), "testDebugUnitTest"], cwd=repo_root / "android", check=False)
            return proc.returncode == 0, (proc.stdout + proc.stderr).strip()[-1000:] or "gradle test passed"
        return True, "android/gradlew not present; skipping local check."

    return False, f"Unknown subsystem: {subsystem}"


def build_fixer_prompt(issue: dict[str, Any], spec: SpecialistSpec) -> str:
    return (
        f"Specialist role: {spec.display_name}\n"
        f"Target subsystem: {spec.subsystem}\n"
        f"Issue JSON:\n{json.dumps(issue, indent=2, sort_keys=True)}\n\n"
        "Return ONLY strict JSON with this schema:\n"
        "{\n"
        '  "summary": "concise fix summary",\n'
        f'  "subsystem": "{spec.subsystem}",\n'
        '  "files": [\n'
        "    {\n"
        '      "path": "repo-relative/path",\n'
        '      "search": "exact unique existing text snippet",\n'
        '      "replace": "replacement text"\n'
        "    }\n"
        "  ],\n"
        '  "confidence": 0.0\n'
        "}\n"
        "Keep the patch minimal (<= 3 files, <= 150 changed lines), within the single "
        "target subsystem, and avoid auth, crypto, session, workflow, migration, or secret files."
    )


def build_verifier_prompt(
    issue: dict[str, Any],
    plan: PatchPlan,
    changes: list[FileChange],
    policy: PolicyDecision,
) -> str:
    diff_text = "\n".join(change.diff for change in changes)
    return (
        f"Issue fingerprint: {issue.get('fingerprint', 'unknown')}\n"
        f"Proposed summary: {plan.summary}\n"
        f"Subsystem: {plan.subsystem}\n"
        f"Deterministic auto-merge policy: {json.dumps(policy.to_dict())}\n"
        f"Unified diff:\n{diff_text[:12000]}\n\n"
        "Return ONLY strict JSON:\n"
        '{"approved": true|false, "privacy_safe": true|false, '
        '"risk": "low"|"medium"|"high", "reason": "concise rationale"}'
    )


def process_issue(
    issue: dict[str, Any],
    *,
    repo_root: Path,
    worker: TelemetryWorkerClient,
    models: GitHubModelsClient,
    dry_run: bool = False,
) -> dict[str, Any]:
    fingerprint = str(issue.get("fingerprint") or "").strip()
    if not fingerprint:
        return {"status": "skipped", "reason": "missing_fingerprint"}

    platform = str(issue.get("platform") or "")
    component = str(issue.get("component") or "")
    message = str(issue.get("sample_message") or issue.get("message") or "")
    spec = route_specialist(platform, component, message)

    raw_plan = models.complete(spec.system_prompt, build_fixer_prompt(issue, spec))
    plan = parse_patch_plan(raw_plan)
    changes = compute_patched_contents(repo_root, plan)

    changed_files = [c.rel_path for c in changes]
    added_lines = sum(c.added_lines for c in changes)
    deleted_lines = sum(c.deleted_lines for c in changes)
    policy = evaluate_auto_merge_policy(
        changed_files,
        added_lines,
        deleted_lines,
        plan.subsystem,
        repo_root=repo_root,
    )

    raw_verdict = models.complete(
        VERIFIER_SYSTEM_PROMPT,
        build_verifier_prompt(issue, plan, changes, policy),
        temperature=0.0,
    )
    verdict = parse_verifier_verdict(raw_verdict)

    if not verdict.approved or not verdict.privacy_safe:
        result = {
            "fingerprint": fingerprint,
            "status": "rejected_by_verifier",
            "subsystem": plan.subsystem,
            "policy": policy.to_dict(),
            "verdict": verdict.__dict__,
        }
        if not dry_run:
            worker.report_issue_status(
                fingerprint,
                "needs_human_review",
                auto_merge=False,
                summary=f"Verifier rejected patch: {verdict.reason}",
            )
        return result

    branch = f"autofix/telemetry-{sanitize_fingerprint_slug(fingerprint)}"
    if dry_run:
        return {
            "fingerprint": fingerprint,
            "status": "dry_run_ready",
            "branch": branch,
            "subsystem": plan.subsystem,
            "changed_files": changed_files,
            "added_lines": added_lines,
            "deleted_lines": deleted_lines,
            "policy": policy.to_dict(),
            "verdict": verdict.__dict__,
        }

    # Record base branch so we can return cleanly between issues.
    base_branch = _run_cmd(["git", "rev-parse", "--abbrev-ref", "HEAD"], cwd=repo_root).stdout.strip()
    _run_cmd(["git", "checkout", "-B", branch], cwd=repo_root)
    try:
        apply_file_changes(changes)
        check_ok, check_output = _run_targeted_check(repo_root, plan.subsystem, changed_files)
        if not check_ok:
            _run_cmd(["git", "checkout", "--", *changed_files], cwd=repo_root, check=False)
            worker.report_issue_status(
                fingerprint,
                "check_failed",
                branch=branch,
                auto_merge=False,
                error=check_output,
            )
            return {
                "fingerprint": fingerprint,
                "status": "check_failed",
                "branch": branch,
                "error": check_output,
            }

        _run_cmd(["git", "add", "--", *changed_files], cwd=repo_root)
        commit_msg = f"fix({plan.subsystem}): {plan.summary}\n\nTelemetry-Fingerprint: {fingerprint}"
        _run_cmd(["git", "commit", "-m", commit_msg], cwd=repo_root)
        _run_cmd(["git", "push", "--force-with-lease", "-u", "origin", branch], cwd=repo_root)

        auto_merge_allowed = policy.allowed and verdict.risk == "low"
        pr_body = (
            f"Automated fix for telemetry error group `{fingerprint}`.\n\n"
            f"- **Subsystem**: `{plan.subsystem}`\n"
            f"- **Files changed**: {len(changed_files)} ({', '.join(f'`{f}`' for f in changed_files)})\n"
            f"- **Lines changed**: +{added_lines} / -{deleted_lines}\n"
            f"- **Verifier**: approved={verdict.approved}, privacy_safe={verdict.privacy_safe}, risk=`{verdict.risk}`\n"
            f"- **Auto-merge policy**: {'ALLOWED' if auto_merge_allowed else 'BLOCKED'}"
            + (f" ({', '.join(policy.reasons)})" if policy.reasons else "")
            + f"\n\n**Summary**: {plan.summary}\n"
        )
        pr_proc = _run_cmd(
            [
                "gh",
                "pr",
                "create",
                "--title",
                f"fix({plan.subsystem}): {plan.summary}"[:72],
                "--body",
                pr_body,
                "--head",
                branch,
            ],
            cwd=repo_root,
        )
        pr_url = pr_proc.stdout.strip().splitlines()[-1]

        if auto_merge_allowed:
            _run_cmd(["gh", "pr", "merge", "--auto", "--squash", pr_url], cwd=repo_root, check=False)
            revert_note = (
                "Auto-merge (squash) has been enabled after passing the strict risk guard "
                f"and independent verifier.\nTo revert if needed: `git revert -m 1 <merge-sha>`."
            )
            _run_cmd(["gh", "pr", "comment", pr_url, "--body", revert_note], cwd=repo_root, check=False)
            status_value = "pr_auto_merge_enabled"
        else:
            _run_cmd(
                ["gh", "pr", "edit", pr_url, "--add-label", "needs-human-review"],
                cwd=repo_root,
                check=False,
            )
            status_value = "needs_human_review"

        worker.report_issue_status(
            fingerprint,
            status_value,
            pr_url=pr_url,
            branch=branch,
            auto_merge=auto_merge_allowed,
            summary=plan.summary,
        )
        return {
            "fingerprint": fingerprint,
            "status": status_value,
            "pr_url": pr_url,
            "branch": branch,
            "auto_merge": auto_merge_allowed,
        }
    finally:
        _run_cmd(["git", "checkout", base_branch], cwd=repo_root, check=False)


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="TPot.G Telemetry Autofix Swarm Orchestrator")
    parser.add_argument("--dry-run", action="store_true", help="Plan and verify without writing or pushing")
    parser.add_argument(
        "--max-issues",
        type=int,
        default=DEFAULT_MAX_ISSUES,
        help="Maximum number of pending telemetry issues to process",
    )
    parser.add_argument(
        "--endpoint",
        default=os.environ.get("TELEMETRY_ENDPOINT", DEFAULT_TELEMETRY_ENDPOINT),
        help="Telemetry Worker base URL",
    )
    parser.add_argument(
        "--models-endpoint",
        default=os.environ.get("GITHUB_MODELS_ENDPOINT", DEFAULT_MODELS_ENDPOINT),
        help="GitHub Models chat completions endpoint",
    )
    parser.add_argument(
        "--model",
        default=os.environ.get("GITHUB_MODELS_MODEL", DEFAULT_MODELS_MODEL),
        help="Model identifier for GitHub Models API",
    )
    parser.add_argument(
        "--repo-root",
        default=".",
        help="Path to the repository root",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    admin_token = os.environ.get("TELEMETRY_ADMIN_TOKEN", "").strip()
    if not admin_token:
        print("TELEMETRY_ADMIN_TOKEN is not set; skipping telemetry autofix run.")
        return 0

    gh_token = os.environ.get("GITHUB_TOKEN", "").strip()
    if not gh_token:
        print("GITHUB_TOKEN is not set; cannot call GitHub Models API.", file=sys.stderr)
        return 1

    repo_root = Path(args.repo_root).resolve()
    worker = TelemetryWorkerClient(args.endpoint, admin_token)
    models = GitHubModelsClient(gh_token, endpoint=args.models_endpoint, model=args.model)

    issues = worker.fetch_pending_issues(max_issues=args.max_issues)
    if not issues:
        print("No pending telemetry issues found.")
        return 0

    results: list[dict[str, Any]] = []
    for issue in issues:
        fp = str(issue.get("fingerprint") or "unknown")
        try:
            outcome = process_issue(
                issue,
                repo_root=repo_root,
                worker=worker,
                models=models,
                dry_run=args.dry_run,
            )
            results.append(outcome)
        except Exception as exc:  # noqa: BLE001
            err_msg = f"{type(exc).__name__}: {exc}"
            results.append({"fingerprint": fp, "status": "error", "error": err_msg})
            if not args.dry_run and fp != "unknown":
                try:
                    worker.report_issue_status(fp, "error", auto_merge=False, error=err_msg)
                except urllib.error.URLError:
                    pass

    print(json.dumps({"processed": len(results), "results": results}, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
