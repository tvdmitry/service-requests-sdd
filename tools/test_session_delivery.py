import argparse
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import session_delivery as delivery


ROOT_SESSION = "01aa0000-0000-7000-8000-000000000001"
CHILD_SESSION = "01aa0000-0000-7000-8000-000000000002"
UNRELATED = "01aa0000-0000-7000-8000-000000000003"
RUN = "01aa0000-0000-7000-8000-000000000004"
TURN = "01aa0000-0000-7000-8000-000000000005"
HEAD = "a" * 40
START = "2026-12-02T00:14:01.007+03:00"
END = "2026-12-02T01:14:01.007+03:00"


def event(kind, payload, at=START):
    return {"type": kind, "timestamp": at, "payload": payload}


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def git_stub(repo, *args):
    return {
        ("remote", "get-url", "origin"): "https://example.invalid/project.git",
        ("rev-parse", "HEAD"): HEAD,
        ("status", "--porcelain"): "",
    }[args]


class SessionDeliveryTest(unittest.TestCase):
    def setUp(self):
        area = tempfile.TemporaryDirectory()
        self.addCleanup(area.cleanup)
        self.root = Path(area.name)
        self.raw = self.root / "private"
        self.repo = self.root / "repository"
        self.home = self.root / "codex"
        self.args = argparse.Namespace(repo=self.repo, raw=self.raw, codex_home=self.home,
                                       output=self.root / "staging")
        stub = patch.object(delivery, "git", git_stub)
        stub.start()
        self.addCleanup(stub.stop)

    def rollout(self, sid, cwd, *, parent=None, completed=True):
        records = [
            event("session_meta", {"id": sid, "cwd": str(cwd), "timestamp": START, "source": "vscode",
                                   "parent_thread_id": parent, "cli_version": "test-version"}),
            event("event_msg", {"type": "task_started", "turn_id": TURN}),
            event("turn_context", {"model": "fixture-model", "turn_id": TURN}),
            event("response_item", {"type": "message", "role": "user",
                                    "content": [{"text": "Test the isolated fixture for demo@example.invalid."}]}),
            event("response_item", {"type": "function_call", "name": "example", "call_id": "call_1",
                                    "arguments": '{"password":"fixture-password"}'}),
            event("response_item", {"type": "function_call_output", "call_id": "call_1",
                                    "output": "unrelated-fixture-name"}),
            event("response_item", {"type": "reasoning", "summary": "fixture-hidden-text", "id": "item-1"}),
            event("event_msg", {"type": "item_completed", "item": {"type": "Reasoning", "id": "item-2",
                                                                   "content": "fixture-hidden-event-copy"}}),
            event("response_item", {"type": "function_call_output", "call_id": "call_2",
                                    "output": "JSESSIONID=fixture-session-cookie"}),
            event("event_msg", {"type": "token_count", "info": {"last_token_usage": {"input_tokens": 2}}}),
        ]
        if completed:
            records += [event("event_msg", {"type": "task_complete", "turn_id": TURN, "duration_ms": 9}, END)]
        raw = delivery.jsonl_bytes(records)
        write(self.home / "sessions" / f"rollout-{sid}.jsonl", raw)
        return raw

    def fixture(self, *, completed=True):
        parent = self.rollout(ROOT_SESSION, self.repo, completed=completed)
        self.rollout(CHILD_SESSION, self.root / "separate-workspace", parent=ROOT_SESSION)
        self.rollout(UNRELATED, self.root / "unrelated")
        write(self.raw / "native" / f"rollout-{ROOT_SESSION}.jsonl", parent)
        run = {"run_id": RUN, "native_session_ids": [ROOT_SESSION], "parent_run_id": None,
               "outcome": "failed", "started_at": START, "ended_at": END,
               "requested_model": "fixture-model", "task": "T11", "reported_turn_usage": []}
        write(self.raw / "runs" / RUN / "run.json", delivery.json_bytes(run))
        write(self.raw / "runs" / RUN / "events.jsonl", delivery.jsonl_bytes(
            [{"type": "thread.started", "thread_id": ROOT_SESSION}, {"type": "turn.failed"}]))
        write(self.raw / "registry.json", delivery.json_bytes({"runs": [run]}))
        write(self.raw / "interventions.jsonl", delivery.jsonl_bytes([{"session_id": ROOT_SESSION, "type": "retry"}]))
        write(self.raw / "t11-reconciliation.json", delivery.json_bytes({"private_terms": ["unrelated-fixture-name"]}))
        return parent

    def package(self):
        staged = self.args.output
        delivery.prepare(self.args)
        sums = delivery.digest((staged / "SHA256SUMS").read_bytes())
        return argparse.Namespace(**{**vars(self.args), "output": self.root / "fixture.zip"},
                                  prepared=staged, commit=HEAD, finished_at=END, reviewed_sha256=sums)

    def test_scoped_clean_archive_preserves_links_failures_and_usage(self):
        original = self.fixture()
        args = self.package()
        delivery.pack(args)
        delivery.verify_zip(args.output, HEAD)
        with zipfile.ZipFile(args.output) as archive:
            self.assertEqual(delivery.decode(archive.read("manifest.json"))["calendar_seconds"], 3600)
            registry = delivery.decode(archive.read("registry.json"))
            self.assertEqual(registry["sessions"][0]["run_ids"], [RUN])
            self.assertEqual(registry["sessions"][1]["parent_session_id"], ROOT_SESSION)
            self.assertEqual(registry["wrapper_runs"][0]["outcome"], "failed")
            self.assertNotIn(f"native/{UNRELATED}/rollout.jsonl", archive.namelist())
            native = archive.read(f"native/{ROOT_SESSION}/rollout.jsonl")
            for value in (b"fixture-password", b"demo@example.invalid", b"fixture-hidden-text",
                          b"fixture-hidden-event-copy", b"fixture-session-cookie", b"unrelated-fixture-name"):
                self.assertNotIn(value, native)
            self.assertIn(b"call_1", native)
            self.assertIn(b"item-2", native)
            self.assertIn(b"input_tokens", native)
        self.assertEqual((self.home / "sessions" / f"rollout-{ROOT_SESSION}.jsonl").read_bytes(), original)

    def test_refuses_open_turn_and_changed_snapshot(self):
        self.fixture(completed=False)
        args = self.package()
        with self.assertRaisesRegex(ValueError, "without observed end"):
            delivery.pack(args)
        self.assertFalse(args.output.exists())
        write(self.raw / "interventions.jsonl", delivery.jsonl_bytes([{"session_id": ROOT_SESSION, "type": "approval"}]))
        with self.assertRaisesRegex(ValueError, "Evidence changed"):
            delivery.pack(args)
        self.assertFalse(args.output.exists())

    def test_refuses_extra_member_even_with_updated_checksums(self):
        self.fixture()
        files, manifest = delivery.reconcile(self.args)
        files["manifest.json"] = delivery.json_bytes(manifest)
        files["unrelated.txt"] = b"fixture"
        files["SHA256SUMS"] = delivery.checksums(files)
        with self.assertRaisesRegex(ValueError, "unexpected ZIP member"):
            delivery.validate(files)


if __name__ == "__main__":
    unittest.main()
