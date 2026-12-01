#!/usr/bin/env python3
"""Local Codex CLI evidence capture. Python >= 3.10; no third-party packages.

Does not export native sessions, redact secrets, spawn agents, or claim completeness.
Raw evidence is private; never publish the raw directory.
"""
import argparse
import collections
from datetime import datetime, timezone
import json
from pathlib import Path
import shutil
import subprocess
import sys
import time
import uuid


def now():
    return datetime.now(timezone.utc).isoformat()


def write_json(path, value):
    temporary = path.with_suffix(path.suffix + '.tmp')
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    temporary.replace(path)


def read_json(path):
    return json.loads(path.read_text(encoding='utf-8'))


def output(command, cwd):
    try:
        result = subprocess.run(command, cwd=cwd, capture_output=True, timeout=15, check=False)
        return result.stdout.decode('utf-8', errors='replace').strip() if result.returncode == 0 else None
    except (OSError, subprocess.SubprocessError):
        return None


def run(args):
    repo = Path(args.repo).resolve()
    root = Path(args.logs).resolve()
    if root.is_relative_to(repo):
        raise SystemExit('Raw logs must be OUTSIDE the repository.')
    if not repo.is_dir() or output(['git', 'rev-parse', '--is-inside-work-tree'], repo) != 'true':
        raise SystemExit('A Git worktree is required.')
    prompt = Path(args.prompt).resolve().read_bytes()
    if not prompt.strip():
        raise SystemExit('Prompt is empty.')
    if args.model == 'YOUR_ACTUAL_MODEL' or not args.model.strip():
        raise SystemExit('Specify an actual available model.')
    if args.parent:
        try:
            uuid.UUID(args.parent)
        except ValueError:
            raise SystemExit('Parent must be a captured run UUID.')
        if not (root / 'runs' / args.parent / 'run.json').is_file():
            raise SystemExit('Parent run not found; reconcile manually for external/native runs.')
    executable = shutil.which(args.codex) or args.codex
    version = output([executable, '--version'], repo)
    before = output(['git', 'rev-parse', 'HEAD'], repo)
    dirty_before = output(['git', 'status', '--porcelain'], repo)
    rid = str(uuid.uuid4())
    folder = root / 'runs' / rid
    folder.mkdir(parents=True, exist_ok=False, mode=0o700)
    (folder / 'prompt.txt').write_bytes(prompt)
    command = [executable, 'exec', '--json', '--sandbox', args.sandbox, '--model', args.model, '-']
    record = {
        'schema_version': 1, 'run_id': rid, 'parent_run_id': args.parent,
        'tool': 'Codex CLI', 'tool_version': version,
        'requested_model': args.model, 'actual_model': None,
        'actual_model_unavailable_reason': 'Confirm from native metadata, if available.',
        'task': args.task, 'prompt_file': 'prompt.txt', 'command': command,
        'source': 'codex exec --json stdout and stderr; external wrapper',
        'sandbox': args.sandbox, 'started_at': now(), 'ended_at': None,
        'duration_seconds': None, 'outcome': 'started', 'exit_code': None,
        'git_head_before': before, 'git_head_after': None,
        'git_dirty_before': dirty_before, 'git_dirty_after': None,
        'native_session_ids': [], 'native_parent_session_id': None,
        'reported_turn_usage': [], 'observed_item_counts': {},
        'observed_event_counts': {}, 'invalid_json_lines': 0,
        'cost': None, 'currency': None,
        'cost_unavailable_reason': 'Not provided by this wrapper; check provider evidence.',
        'limitations': ['Native and nested sessions require separate reconciliation.',
                        'Counts cover only observed stdout events; not a provider total.',
                        'Usage preserved per event; no assumed summation.',
                        'CLI exit status does not establish feature correctness.'],
    }
    if version is None:
        record['tool_version_unavailable_reason'] = 'codex --version did not return a usable result.'
    write_json(folder / 'run.json', record)
    print(f'Run ID: {rid}\nPrivate logs: {folder}', flush=True)
    event_counts = collections.Counter()
    item_counts = collections.Counter()
    invalid = 0
    start = time.monotonic()
    proc = None
    code = None
    error = None
    interrupted = False
    try:
        with (folder / 'prompt.txt').open('rb') as stdin, \
             (folder / 'events.jsonl').open('wb') as stdout, \
             (folder / 'stderr.log').open('wb') as stderr:
            proc = subprocess.Popen(command, cwd=repo, stdin=stdin, stdout=subprocess.PIPE, stderr=stderr)
            assert proc.stdout is not None
            with proc.stdout:
                for line in proc.stdout:
                    stdout.write(line)
                    stdout.flush()
                    try:
                        event = json.loads(line)
                        if not isinstance(event, dict):
                            invalid += 1
                            continue
                        kind = event.get('type', 'unknown')
                        if not isinstance(kind, str):
                            kind = 'unknown'
                        event_counts[kind] += 1
                        if kind == 'thread.started' and isinstance(event.get('thread_id'), str):
                            if event['thread_id'] not in record['native_session_ids']:
                                record['native_session_ids'].append(event['thread_id'])
                                write_json(folder / 'run.json', record)
                        if kind == 'item.completed' and isinstance(event.get('item'), dict):
                            item_kind = event['item'].get('type', 'unknown')
                            if isinstance(item_kind, str):
                                item_counts[item_kind] += 1
                        if isinstance(event.get('usage'), dict):
                            record['reported_turn_usage'].append({'event_type': kind, 'usage': event['usage']})
                        # Do not echo raw prompts, tool payloads or reasoning to the console.
                        if kind in {'thread.started', 'turn.completed', 'turn.failed', 'error'}:
                            print(kind, flush=True)
                        elif kind == 'item.completed' and isinstance(event.get('item'), dict):
                            print('item.completed: ' + str(event['item'].get('type', 'unknown')), flush=True)
                    except (UnicodeError, json.JSONDecodeError):
                        invalid += 1
            code = proc.wait()
    except KeyboardInterrupt:
        interrupted = True
        if proc is not None and proc.poll() is None:
            proc.terminate()
            try:
                code = proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                code = proc.wait()
        error = 'Interrupted by operator. Reconcile native logs and child processes.'
    except Exception as exc:
        error = f'{type(exc).__name__}: {exc}'
        if proc is not None and proc.poll() is None:
            proc.kill()
            code = proc.wait()
    finally:
        if interrupted:
            outcome = 'interrupted'
        elif error or code != 0:
            outcome = 'failed'
        elif event_counts['turn.failed'] or event_counts['error'] or invalid or not event_counts['turn.completed']:
            outcome = 'needs_review'
        else:
            outcome = 'process_completed_unverified'
        record.update(ended_at=now(), duration_seconds=round(time.monotonic() - start, 3),
                      outcome=outcome, exit_code=code, wrapper_error=error,
                      git_head_after=output(['git', 'rev-parse', 'HEAD'], repo),
                      git_dirty_after=output(['git', 'status', '--porcelain'], repo),
                      observed_event_counts=dict(event_counts), observed_item_counts=dict(item_counts),
                      invalid_json_lines=invalid)
        if not record['reported_turn_usage']:
            record['usage_unavailable_reason'] = 'No usage object observed in stdout; check native export.'
        if not record['native_session_ids']:
            record['native_session_id_unavailable_reason'] = 'No thread.started ID observed; check native export.'
        write_json(folder / 'run.json', record)
        print(f'Outcome: {outcome}. Review {folder / "events.jsonl"} and stderr.log locally.', flush=True)
    return 0 if outcome == 'process_completed_unverified' else (130 if interrupted else 1)


def link(args):
    try:
        uuid.UUID(args.run)
    except ValueError:
        raise SystemExit('Invalid run UUID.')
    if args.commit and (len(args.commit) not in (40, 64) or any(c not in '0123456789abcdefABCDEF' for c in args.commit)):
        raise SystemExit('Use the full Git SHA, not a short hash.')
    folder = Path(args.logs).resolve() / 'runs' / args.run
    if not (folder / 'run.json').is_file():
        raise SystemExit('Run not found.')
    target = folder / 'links.json'
    links = read_json(target) if target.exists() else []
    links.append({'at': now(), 'commit_sha': args.commit, 'stage': args.stage,
                  'note': args.note, 'source': 'human-supplied link; verify commit in Git'})
    write_json(target, links)
    print('Link recorded. Verify the SHA and regenerate the index before delivery.')
    return 0


def index(args):
    root = Path(args.logs).resolve()
    runs = []
    for path in sorted((root / 'runs').glob('*/run.json')):
        entry = read_json(path)
        links_path = path.parent / 'links.json'
        entry['human_commit_links'] = read_json(links_path) if links_path.exists() else []
        entry['evidence_relative_path'] = str(path.parent.relative_to(root).as_posix())
        runs.append(entry)
    if not runs:
        raise SystemExit('No recorded runs found.')
    runs.sort(key=lambda x: x['started_at'])
    completed = [r for r in runs if r['ended_at'] is not None]
    result = {'schema_version': 1, 'generated_at': now(),
              'status': 'PRELIMINARY: outer CLI runs only; reconcile all native and manual sessions',
              'first_observed_start': runs[0]['started_at'],
              'last_observed_end': max((r['ended_at'] for r in completed), default=None),
              'sum_completed_outer_run_seconds': sum(r['duration_seconds'] for r in completed if r['duration_seconds'] is not None),
              'unfinished_run_count': len(runs) - len(completed),
              'usage_note': 'Raw per-event usage; do not assume aggregate totals or double-count children.',
              'runs': runs}
    write_json(root / 'registry.json', result)
    print(f'Preliminary registry: {root / "registry.json"} ({len(runs)} outer runs).')
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='command', required=True)
    p = sub.add_parser('run')
    p.add_argument('--repo', default='.')
    p.add_argument('--logs', required=True)
    p.add_argument('--task', required=True)
    p.add_argument('--model', required=True)
    p.add_argument('--prompt', required=True)
    p.add_argument('--parent')
    p.add_argument('--sandbox', choices=['read-only', 'workspace-write'], default='workspace-write')
    p.add_argument('--codex', default='codex', help='CLI executable path; override for local testing')
    p.set_defaults(handler=run)
    p = sub.add_parser('link')
    p.add_argument('--logs', required=True)
    p.add_argument('--run', required=True)
    p.add_argument('--commit')
    p.add_argument('--stage', required=True)
    p.add_argument('--note', default='')
    p.set_defaults(handler=link)
    p = sub.add_parser('index')
    p.add_argument('--logs', required=True)
    p.set_defaults(handler=index)
    args = parser.parse_args()
    return args.handler(args)


if __name__ == '__main__':
    sys.exit(main())
