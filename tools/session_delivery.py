#!/usr/bin/env python3
"""Reconcile and package project-scoped Codex evidence with Python 3.10+."""

import argparse
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
from urllib.parse import urlsplit
import zipfile


UUID = r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
SHA = r"[0-9a-f]{40}"
MSK = timezone(timedelta(hours=3))
HIDDEN_CONTENT = {"reasoning", "agent_reasoning", "agent_reasoning_raw_content", "contextcompaction"}
LOCAL_FIELDS = {
    "account_id", "creator_account_id", "creator_user_id", "cwd", "workspace_roots",
    "runtime_workspace_roots", "file_system_sandbox_policy", "internal_chat_message_metadata_passthrough",
    "base_instructions", "encrypted_content", "replacement_history", "retained_context",
    "replacement_history_metadata", "permission_profile", "active_permission_profile",
}
KEY = re.compile(
    r"(?i)(?:^|[_-])(?:password|passwd|secret|cookie|authorization|credential)s?(?:$|[_-])"
    r"|api[-_]?key|access[-_]?token|refresh[-_]?token|client[-_]?secret|set-cookie"
    r"|^(?:token|id[-_]?token|session[-_]?token|jsessionid|phpsessid|sessionid)$"
)
RULES = {
    "api_keys_tokens_private_keys": re.compile(
        r"(?i)\b(?:sk-[a-z0-9_-]{12,}|gh[pousr]_[a-z0-9]{12,}|github_pat_[a-z0-9_]{12,}|"
        r"xox[baprs]-[a-z0-9-]{10,}|(?:AKIA|ASIA)[A-Z0-9]{16}|eyJ[\w-]+\.eyJ[\w-]+\.[\w-]+)\b"
        r"|-----BEGIN [^-\r\n]*PRIVATE KEY-----|\b(?:bearer|basic)\s+[A-Za-z0-9+/._=-]{8,}"
    ),
    "credentials_cookies_environment": re.compile(
        r"""(?ix)(?:\b(?:[\w-]{0,80}(?:password|passwd|secret|api[-_]?key|access[-_]?token|"""
        r"""refresh[-_]?token|authorization|set-cookie|cookie|client[-_]?secret)|token|jsessionid|phpsessid|sessionid)["']?\s*[:=]\s*\S"""
        r"""|(?:https?|postgres(?:ql)?|redis)://[^\s/@:]+:[^\s/@]+@|\b(?:\d{1,3}\.){3}\d{1,3}:[^\s]*@"""
        r"""|\b(?:get-childitem\s+env:|printenv|auth\.json|\.sandbox-secrets)\b)"""
    ),
    "email_phone_personal_paths": re.compile(
        r"(?i)(?<![\w.+-])[\w.+-]{1,64}@[\w.-]{1,253}\.[a-z]{2,}|(?<!\w)\+\d[\d ()-]{8,18}\d(?!\w)"
        r"|[a-z]:[/\\]+users[/\\]+[^/\\\s]+|/(?:home|Users)/[^/\s]+"
    ),
    "binary_or_unreviewable": re.compile(r"(?i)data:[^\s,]+;base64,|[A-Za-z0-9+/]{160,}={0,2}"),
}


def fail(message):
    raise ValueError(message)


def json_bytes(value):
    return (json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n").encode()


def jsonl_bytes(values):
    return "".join(json.dumps(value, ensure_ascii=False, allow_nan=False) + "\n" for value in values).encode()


def decode(raw):
    return json.loads(raw.decode("utf-8-sig"), parse_constant=lambda _: fail("Non-finite JSON number"))


def read(path):
    return decode(path.read_bytes())


def lines(raw):
    return [decode(line) for line in raw.splitlines() if line.strip()]


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def timestamp(value):
    result = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if result.utcoffset() is None:
        fail("Timestamp requires a timezone")
    return result


def matches(pattern, value):
    return isinstance(value, str) and re.fullmatch(pattern, value) is not None


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args], text=True, encoding="utf-8").strip()


def checked_remote(url):
    parsed = urlsplit(url)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment:
        fail("Use a public HTTPS repository URL without credentials or URL parameters")
    return url


class Sanitizer:
    def __init__(self, extra):
        self.log = []
        self.extra = [term.casefold() for term in extra if isinstance(term, str) and term.strip()]

    def clean_file(self, name, value):
        tally = Counter()
        cleaned = self.clean(value, tally)
        self.log.extend({"file": name, "category": key, "fields": count} for key, count in sorted(tally.items()))
        return cleaned

    def clean(self, value, tally):
        if isinstance(value, list):
            return [self.clean(item, tally) for item in value]
        if isinstance(value, dict):
            kind = value.get("type")
            if isinstance(kind, str) and kind.casefold() in HIDDEN_CONTENT:
                tally["hidden_reasoning"] += 1
                return {**{key: value[key] for key in ("type", "id") if key in value}, "redacted": "hidden_reasoning"}
            cleaned = {}
            for key, item in value.items():
                if key in LOCAL_FIELDS:
                    tally["local_identity_context"] += 1
                elif KEY.search(key):
                    tally["credential_fields"] += 1
                    cleaned[key] = "[REDACTED]"
                else:
                    cleaned[key] = self.clean(item, tally)
            return cleaned
        if not isinstance(value, str):
            return value
        identity = RULES["email_phone_personal_paths"]
        value, removed = identity.subn("[REDACTED: local_identity]", value)
        if removed:
            tally["email_phone_personal_paths"] += removed
        categories = [category for category, pattern in RULES.items() if pattern is not identity and pattern.search(value)]
        if any(term in value.casefold() for term in self.extra):
            categories.append("locally_identified_private_or_unrelated_content")
        if not categories:
            return value
        tally.update(categories)
        return "[REDACTED: " + ", ".join(categories) + "]"


def notes_from(root):
    path = root / "t11-reconciliation.json"
    return read(path) if path.is_file() else {}


def worktree_metadata(path):
    with path.open("rb") as file:
        row = decode(file.readline())
    meta = row.get("payload", {})
    if row.get("type") != "session_meta" or not matches(UUID, meta.get("id")):
        fail("Unexpected native session header")
    return meta


def native_candidates(repo, root, codex_home, explicit):
    candidates = []
    roots = {"desktop_sessions": codex_home / "sessions", "desktop_archived": codex_home / "archived_sessions",
             "private_native_copy": root / "native"}
    for source, folder in roots.items():
        for path in sorted(folder.rglob("rollout-*.jsonl")):
            try:
                meta = worktree_metadata(path)
            except (ValueError, KeyError, OSError):
                if any(sid in path.name for sid in explicit):
                    fail("An explicitly scoped native session header could not be read")
                continue
            candidates.append((source, path, meta))
    included = set(explicit)
    for _, _, meta in candidates:
        if meta.get("cwd") and Path(meta["cwd"]).resolve() == repo:
            included.add(meta["id"])
    while True:
        related = {
            meta["id"] for _, _, meta in candidates if meta.get("parent_thread_id") in included
        }
        if related <= included:
            break
        included.update(related)
    selected = defaultdict(list)
    for source, path, meta in candidates:
        if meta["id"] in included:
            selected[meta["id"]].append((source, path))
    return selected, sorted(included - selected.keys())


def native_copy(choices):
    copies = [(source, path.read_bytes()) for source, path in choices]
    raw = max(copies, key=lambda copy: len(copy[1]))[1]
    for _, other in copies:
        if not raw.replace(b"\r\n", b"\n").startswith(other.replace(b"\r\n", b"\n")):
            fail("Conflicting copies of a native session")
    return raw, [{"source": source, "sha256": digest(content), "bytes": len(content)} for source, content in copies]


def native_details(events):
    meta = events[0]["payload"]
    turns = {}
    tool_calls = set()
    token_events = Counter()
    models = set()
    user_messages = []
    start = meta["timestamp"]
    ended = None
    for e in events:
        payload = e.get("payload", {})
        kind = payload.get("type", e.get("type"))
        turn = payload.get("turn_id")
        if kind == "turn_context" and payload.get("model"):
            models.add(payload["model"])
        if kind in {"task_started", "task_complete", "turn_aborted"} and turn:
            detail = turns.setdefault(turn, {"turn_id": turn, "started_at": None, "ended_at": None,
                                             "duration_ms": None, "outcome": "end_event_unavailable"})
            if kind == "task_started":
                detail["started_at"] = e["timestamp"]
            else:
                ended = e["timestamp"]
                detail.update(ended_at=ended, duration_ms=payload.get("duration_ms"),
                              outcome="failed" if payload.get("error") else kind)
        if kind in {"function_call", "custom_tool_call"} and payload.get("call_id"):
            tool_calls.add(payload["call_id"])
        if kind in {"token_count", "token_usage_record"}:
            token_events[kind] += 1
        if kind == "message" and payload.get("role") == "user":
            parts = [item["text"] for item in payload.get("content", []) if isinstance(item.get("text"), str)]
            user_messages.extend(part.strip() for part in parts if len(part.strip()) > 10
                                 and not part.lstrip().startswith(("# AGENTS.md", "<environment_context>", "<user_action>")))
    last_turn = next(reversed(turns.values()), {})
    if not last_turn.get("ended_at"):
        ended = None
    tool = {"exec": "Codex CLI", "vscode": "Codex Desktop"}.get(
        meta["source"] if isinstance(meta.get("source"), str) else "", "Codex native subagent")
    return {"session_id": meta["id"], "parent_session_id": meta.get("parent_thread_id"),
            "tool": tool, "tool_version": meta.get("cli_version"), "thread_source": meta.get("thread_source"),
            "observed_models": sorted(models), "started_at": start, "ended_at": ended,
            "native_git_head": (meta.get("git") or {}).get("commit_hash"),
            "turns": list(turns.values()), "native_event_count": len(events),
            "observed_tool_calls": len(tool_calls), "usage_event_counts": dict(token_events),
            "cost": None, "currency": None, "cost_unavailable_reason": "No provider cost in local sources",
            "task_excerpt": user_messages[0].splitlines()[0][:240] if user_messages else None,
            "outcome": last_turn.get("outcome", "unavailable")}


def references(value, field_names):
    if isinstance(value, list):
        return {found for item in value for found in references(item, field_names)}
    if not isinstance(value, dict):
        return set()
    return {item for key, item in value.items() if key in field_names and matches(UUID, item)} | {
        found for item in value.values() for found in references(item, field_names)
    }


SESSION_KEYS = {"session_id", "native_session_id", "review_native_session_id", "parent_session_id",
                "parent_native_session_id", "acceptance_session_id", "owner_verify_session_id", "previous_review_session_id"}
RUN_KEYS = {"run_id", "review_run_id", "recorded_run_id", "related_run_id", "retry_of_run_id"}


def parent_claims(value):
    if isinstance(value, list):
        return [claim for item in value for claim in parent_claims(item)]
    if not isinstance(value, dict):
        return []
    sid = value.get("session_id") or value.get("native_session_id")
    parent = value.get("parent_session_id") or value.get("parent_native_session_id")
    nested = [claim for item in value.values() for claim in parent_claims(item)]
    if matches(UUID, sid) and matches(UUID, parent):
        nested.append((sid, parent))
    return nested


def reconcile(args):
    files = {}
    root, repo = args.raw.resolve(), args.repo.resolve()
    if not root.is_dir() or root.is_relative_to(repo):
        fail("A dedicated raw directory outside Git is required")
    notes = notes_from(root)
    sanitizer = Sanitizer(notes.get("private_terms", []))
    findings = []

    def save(name, value, *, stream=False, plain=False):
        cleaned = sanitizer.clean_file(name, value)
        files[name] = cleaned.encode() if plain else jsonl_bytes(cleaned) if stream else json_bytes(cleaned)

    source_paths = [root / "preparation.json", root / "reconciliation.json", *sorted((root / "phase-links").glob("*.json")),
                    *sorted(root.glob("t10-closure-*.json"))]
    records = {p.name: read(p) for p in source_paths if p.is_file()}
    records.update(notes.get("phase_links", {}))
    interventions_path = root / "interventions.jsonl"
    interventions = lines(interventions_path.read_bytes()) if interventions_path.is_file() else []
    if not interventions:
        findings.append("Human interventions source is empty or missing")
    for name, value in records.items():
        if not re.fullmatch(r"[A-Za-z0-9_.-]+\.json", name):
            fail("Invalid phase record name")
        save(f"phases/{name}", value)
    save("interventions.jsonl", interventions, stream=True)
    explicit = references(list(records.values()) + interventions, SESSION_KEYS)
    linked_runs = defaultdict(list)
    runs = []
    for path in sorted((root / "runs").glob("*/run.json")):
        record = read(path)
        rid = record["run_id"]
        if path.parent.name != rid or not matches(UUID, rid):
            fail("Wrapper run directory and record ID differ")
        events_path = path.with_name("events.jsonl")
        wrapper_events = lines(events_path.read_bytes()) if events_path.is_file() else []
        ids = record["native_session_ids"]
        observed = {event.get("thread_id") for event in wrapper_events if event.get("type") == "thread.started"}
        if observed != set(ids):
            findings.append(f"Wrapper/native IDs disagree for {rid}")
        if not wrapper_events:
            findings.append(f"Wrapper events unavailable for {rid}")
        for sid in ids:
            if not matches(UUID, sid):
                fail("Invalid wrapper/native ID")
            linked_runs[sid].append(record)
            explicit.add(sid)
        add_links = path.with_name("links.json")
        record["links"] = read(add_links) if add_links.is_file() else []
        record["duration_scope"] = "wrapper process; do not add to native time for the same work"
        runs.append(record)
        save(f"runs/{rid}/run.json", record)
        save(f"runs/{rid}/events.jsonl", wrapper_events, stream=True)
        for name in ("prompt.txt", "stderr.log"):
            raw = path.with_name(name)
            if raw.is_file():
                save(f"runs/{rid}/{name}", raw.read_text(encoding="utf-8-sig", errors="replace"), plain=True)

    index_path = root / "registry.json"
    indexed = read(index_path).get("runs", []) if index_path.is_file() else []
    keys = ("run_id", "native_session_ids", "parent_run_id", "started_at", "ended_at", "outcome", "exit_code")
    index_matches = sorted(tuple(str(item.get(k)) for k in keys) for item in indexed) == sorted(
        tuple(str(item.get(k)) for k in keys) for item in runs)
    if not index_matches:
        findings.append("Wrapper index differs from run.json records")
    by_run = {run["run_id"]: run for run in runs}
    for run in runs:
        if run.get("parent_run_id") and run["parent_run_id"] not in by_run:
            findings.append(f"Missing wrapper parent for {run['run_id']}")
        if not run.get("ended_at"):
            findings.append(f"Wrapper end unavailable for {run['run_id']}")

    native, missing = native_candidates(repo, root, args.codex_home.resolve(), explicit)
    findings.extend(f"Native source missing for {sid}" for sid in missing)
    phase_parents = defaultdict(set)
    for sid, parent in parent_claims(list(records.values())):
        phase_parents[sid].add(parent)
    sessions = []
    usage = []
    for sid, copies in sorted(native.items()):
        raw, sources = native_copy(copies)
        events = lines(raw)
        session = native_details(events)
        if session["session_id"] != sid:
            fail("Native session changed during scan; retry")
        save(f"native/{sid}/rollout.jsonl", events, stream=True)
        session["native_sources"] = sources
        session["run_ids"] = [run["run_id"] for run in linked_runs[sid]]
        session["phases"] = [name for name, record in records.items() if sid in references(record, SESSION_KEYS)]
        session["requested_models"] = sorted({run["requested_model"] for run in linked_runs[sid] if run.get("requested_model")})
        session["tasks"] = sorted({run["task"] for run in linked_runs[sid]})
        session["phase_parent_session_ids"] = sorted(phase_parents[sid])
        session["wrapper_outcomes"] = [run["outcome"] for run in linked_runs[sid]]
        gaps = {"tool_version": "No version in native metadata", "observed_models": "No model in turn context",
                "ended_at": "No end event for last started turn", "usage_event_counts": "No native usage events",
                "task_excerpt": "No standalone task message; see linked prompt and phase records"}
        session["unavailable"] = {key: reason for key, reason in gaps.items() if not session[key]}
        if session["parent_session_id"] and session["parent_session_id"] not in native:
            findings.append(f"Native parent missing for {sid}")
        sessions.append(session)
        usage.append({"session_id": sid, "native_event_counts": session["usage_event_counts"],
                      "observed_tool_calls": session["observed_tool_calls"], "cost": None, "currency": None,
                      "unavailable": {"cost": session["cost_unavailable_reason"]},
                      "wrapper_turn_usage": {run["run_id"]: run["reported_turn_usage"] for run in linked_runs[sid]}})
    if not sessions:
        fail("No scoped native sessions were found")
    known_attempts = references(list(records.values()) + interventions, RUN_KEYS)
    detached = {}
    for rid in sorted(known_attempts - by_run.keys()):
        candidates = [record for record in records.values() if rid in references(record, RUN_KEYS)]
        if not candidates or rid not in notes.get("missing_wrapper_sources", {}):
            findings.append(f"Referenced wrapper record is missing for {rid}; document the source and impact")
            continue
        detail = notes["missing_wrapper_sources"][rid]
        sid = detail["native_session_id"]
        if sid not in native:
            findings.append(f"Reconciled attempt {rid} has no native evidence")
        else:
            session = next(item for item in sessions if item["session_id"] == sid)
            session.setdefault("reconciled_attempt_ids", []).append(rid)
        detached[rid] = {"run_id": rid, "native_session_id": sid, "source_status": "wrapper_files_unavailable",
                         "detail": detail,
                         "source_phases": [name for name, value in records.items() if value in candidates],
                         "duration_seconds": None, "cost": None, "currency": None}
    registry = {"sessions": sessions, "wrapper_runs": runs, "reconciled_attempts_without_wrapper_files": list(detached.values()),
                "findings": findings,
                "coverage_notes": notes.get("coverage_notes", [])}
    save("registry.json", registry)
    save("usage.json", usage)
    files["redactions.jsonl"] = jsonl_bytes(sanitizer.log)
    files["README.md"] = (Path(__file__).resolve().parents[1] / "docs/delivery/archive-readme.md").read_bytes()
    start = min(timestamp(s["started_at"]) for s in sessions)
    last = max((timestamp(s["ended_at"]) for s in sessions if s["ended_at"]), default=None)
    count_turns = [turn for s in sessions for turn in s["turns"]]
    ended_turns = [turn for turn in count_turns if turn["ended_at"]]
    session_spans = [(timestamp(s["ended_at"]) - timestamp(s["started_at"])).total_seconds()
                     for s in sessions if s["ended_at"]]
    child_turns = [t for s in sessions if s["parent_session_id"] for t in s["turns"] if t["ended_at"]]
    manifest = {
        "schema_version": 1, "repo_url": checked_remote(git(repo, "remote", "get-url", "origin")),
        "prepared_head": git(repo, "rev-parse", "HEAD"),
        "started_at": start.astimezone(MSK).isoformat(),
        "deadline_at": (start + timedelta(hours=72)).astimezone(MSK).isoformat(),
        "last_observed_end_at": last.astimezone(MSK).isoformat() if last else None,
        "calendar_to_last_observed_end_seconds": (last - start).total_seconds() if last else None,
        "unique_native_sessions": len(sessions), "wrapper_attempts_with_files": len(runs),
        "reconciled_attempts_without_wrapper_files": len(detached),
        "native_copies_in_scope": sum(len(s["native_sources"]) for s in sessions),
        "native_sessions_without_last_end": sum(s["ended_at"] is None for s in sessions),
        "native_turns": len(count_turns), "native_turns_without_end": len(count_turns) - len(ended_turns),
        "native_sum_observed_session_span_seconds": round(sum(session_spans), 3),
        "native_sum_reported_turn_seconds": sum(t["duration_ms"] or 0 for t in ended_turns) / 1000,
        "native_child_reported_turn_seconds": sum(t["duration_ms"] or 0 for t in child_turns) / 1000,
        "native_ended_turns_without_duration": sum(t["duration_ms"] is None for t in ended_turns),
        "wrapper_sum_reported_attempt_seconds": round(sum(r.get("duration_seconds") or 0 for r in runs), 3),
        "wrapper_index_matches": index_matches,
        "findings_count": len(findings),
    }
    categories = Counter()
    for row in sanitizer.log:
        categories[row["category"]] += row["fields"]
    manifest["redactions"] = dict(categories)
    return files, manifest


def checksums(files):
    return "".join(f"{digest(blob)}  {name}\n" for name, blob in sorted(files.items())).encode()


def validate(files, *, final=False):
    if files.pop("SHA256SUMS", None) != checksums(files):
        fail("Archive checksums or file set differ")
    manifest = decode(files["manifest.json"])
    registry = decode(files["registry.json"])
    known_sessions = {s["session_id"] for s in registry["sessions"]}
    known_runs = {r["run_id"] for r in registry["wrapper_runs"]}
    if len(known_sessions) != len(registry["sessions"]) or len(known_runs) != len(registry["wrapper_runs"]):
        fail("Duplicate identity in registry")
    usage = decode(files["usage.json"])
    if {entry["session_id"] for entry in usage} != known_sessions or len(usage) != len(known_sessions):
        fail("Usage and session registry disagree")
    required = {"manifest.json", "registry.json", "usage.json", "redactions.jsonl", "README.md", "interventions.jsonl"}
    required.update(f"native/{sid}/rollout.jsonl" for sid in known_sessions)
    required.update(f"runs/{rid}/{name}" for rid in known_runs for name in ("run.json", "events.jsonl"))
    allowed = required | {f"runs/{rid}/{name}" for rid in known_runs for name in ("prompt.txt", "stderr.log")}
    allowed.update(name for name in files if re.fullmatch(r"phases/[A-Za-z0-9_.-]+\.json", name))
    if not required <= files.keys() <= allowed:
        fail("Missing evidence or unexpected ZIP member")
    if manifest["unique_native_sessions"] != len(known_sessions) or manifest["wrapper_attempts_with_files"] != len(known_runs):
        fail("Manifest counts do not match registry")
    if manifest["findings_count"] != len(registry["findings"]):
        fail("Manifest findings do not match registry")
    detached = registry["reconciled_attempts_without_wrapper_files"]
    detached_ids = {item["run_id"] for item in detached}
    if (known_runs & detached_ids or len(detached_ids) != len(detached)
            or manifest["reconciled_attempts_without_wrapper_files"] != len(detached)
            or any(item["native_session_id"] not in known_sessions for item in detached)):
        fail("Reconciled attempt links or counts do not match")
    for name, blob in files.items():
        path = PurePosixPath(name)
        if path.is_absolute() or ".." in path.parts or "\\" in name:
            fail("Unsafe archive path")
        if name.endswith(".json"):
            decode(blob)
        if name.endswith(".jsonl"):
            lines(blob)
    for sid in known_sessions:
        export = lines(files[f"native/{sid}/rollout.jsonl"])
        session = next(s for s in registry["sessions"] if s["session_id"] == sid)
        observed = native_details(export)
        for key in ("session_id", "parent_session_id", "started_at", "ended_at", "turns", "observed_models",
                    "native_event_count", "observed_tool_calls", "usage_event_counts"):
            if session[key] != observed[key]:
                fail(f"Native evidence and registry differ for {sid}: {key}")
        expected = {r["run_id"] for r in registry["wrapper_runs"] if sid in r["native_session_ids"]}
        if set(session["run_ids"]) != expected:
            fail(f"Reverse wrapper link differs for {sid}")
        if set(session.get("reconciled_attempt_ids", [])) != {r["run_id"] for r in detached if sid == r["native_session_id"]}:
            fail(f"Reverse reconciled attempt link differs for {sid}")
    for run in registry["wrapper_runs"]:
        rid = run["run_id"]
        events = lines(files[f"runs/{rid}/events.jsonl"])
        stored_run = decode(files[f"runs/{rid}/run.json"])
        ids = {e.get("thread_id") for e in events if e.get("type") == "thread.started"}
        if run != stored_run or (final and (ids != set(run["native_session_ids"]) or not ids <= known_sessions)):
            fail(f"Wrapper evidence and registry differ for {rid}")
    if final:
        checked_remote(manifest["repo_url"])
        if not matches(SHA, manifest.get("final_commit_sha")) or manifest["prepared_head"] != manifest["final_commit_sha"]:
            fail("Final commit does not match the prepared Git HEAD")
        if manifest["findings_count"] or manifest["native_sessions_without_last_end"]:
            fail("Final archive contains unresolved reconciliation findings or a session without observed end")
        start, finish, last = map(timestamp, (manifest["started_at"], manifest["finished_at"], manifest["last_observed_end_at"]))
        if start > last or finish < last or manifest["calendar_seconds"] != (finish - start).total_seconds():
            fail("The calendar duration does not agree with the timestamps")
        if finish > start + timedelta(hours=72):
            fail("Completion timestamp exceeds the 72 h deadline")
    return manifest


def outside(path, repo):
    resolved = path.resolve()
    if resolved.is_relative_to(repo.resolve()):
        fail("The output must be outside Git")
    return resolved


def prepare(args):
    target = outside(args.output, args.repo)
    if target.exists():
        fail("Use a new private staging directory")
    files, manifest = reconcile(args)
    files["manifest.json"] = json_bytes(manifest)
    sums = checksums(files)
    files["SHA256SUMS"] = sums
    validate(files.copy())
    target.mkdir(mode=0o700)
    for name, blob in files.items():
        path = target / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(blob)
    print(json_bytes(manifest).decode(), end="")
    print(f"Prepared SHA256SUMS: {digest(sums)}")


def verify_zip(path, commit):
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)) or archive.testzip() is not None:
            fail("Duplicate ZIP member or CRC failure")
        manifest = validate({name: archive.read(name) for name in names}, final=True)
    if manifest["final_commit_sha"] != commit:
        fail("Archive belongs to a different commit")
    print(f"Verified {len(names)} files for {commit}")


def pack(args):
    if git(args.repo, "status", "--porcelain") or git(args.repo, "rev-parse", "HEAD") != args.commit:
        fail("Archive requires a clean repository at --commit")
    target = outside(args.output, args.repo)
    staging = outside(args.prepared, args.repo)
    if target.exists():
        fail("Refusing to overwrite an existing archive")
    staged = {p.relative_to(staging).as_posix(): p.read_bytes() for p in staging.rglob("*") if p.is_file()}
    sums = staged.get("SHA256SUMS", b"")
    if not sums or digest(sums) != args.reviewed_sha256:
        fail("Provide the SHA-256 of SHA256SUMS from the reviewed private staging directory")
    manifest = validate(staged.copy())
    live_files, live_manifest = reconcile(args)
    live_files["manifest.json"] = json_bytes(live_manifest)
    if checksums(live_files) != sums:
        fail("Evidence changed since preparation; generate and review a new staging directory")
    finish = timestamp(args.finished_at)
    start = timestamp(manifest["started_at"])
    if not manifest["last_observed_end_at"] or finish < timestamp(manifest["last_observed_end_at"]):
        fail("Completion must be at or after the last observed end")
    manifest.update(final_commit_sha=args.commit, finished_at=finish.astimezone(MSK).isoformat(),
                    calendar_seconds=(finish - start).total_seconds(), reviewed_staging_sha256=args.reviewed_sha256)
    live_files["manifest.json"] = json_bytes(manifest)
    live_files["SHA256SUMS"] = checksums(live_files)
    validate(live_files.copy(), final=True)
    with zipfile.ZipFile(target, "x", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, blob in sorted(live_files.items()):
            archive.writestr(name, blob)
    verify_zip(target, args.commit)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    for action in ("prepare", "pack", "verify"):
        sub = commands.add_parser(action)
        if action in {"prepare", "pack"}:
            sub.add_argument("--repo", type=Path, default=Path.cwd())
            sub.add_argument("--raw", type=Path, required=True)
            sub.add_argument("--codex-home", type=Path, default=Path.home() / ".codex")
            sub.add_argument("--output", type=Path, required=True)
        if action in {"pack", "verify"}:
            sub.add_argument("--commit", required=True)
        if action == "pack":
            sub.add_argument("--prepared", type=Path, required=True)
            sub.add_argument("--reviewed-sha256", required=True)
            sub.add_argument("--finished-at", required=True)
        if action == "verify":
            sub.add_argument("archive", type=Path)
    args = parser.parse_args()
    try:
        if args.action == "verify":
            verify_zip(args.archive, args.commit)
        else:
            {"prepare": prepare, "pack": pack}[args.action](args)
    except (ValueError, OSError, KeyError, TypeError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        print(f"Evidence check failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
