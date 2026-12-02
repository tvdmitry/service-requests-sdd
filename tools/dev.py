"""Build and verify the service using the same containers locally and in CI."""

import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import subprocess
import sys
from urllib.error import URLError
from urllib.request import HTTPCookieProcessor, ProxyHandler, Request, build_opener
from uuid import uuid4


ROOT = Path(__file__).resolve().parents[1]
COMPOSE = ["docker", "compose", "-f", "compose.yaml"]


def run(command, *, capture=False, check=True):
    print(subprocess.list2cmdline(command), flush=True)
    result = subprocess.run(
        command, cwd=ROOT, check=check, text=True, capture_output=capture
    )
    return result.stdout.strip() if capture else result.returncode


@contextmanager
def isolated_project():
    project = f"service-requests-check-{uuid4().hex[:12]}"
    compose = [
        *COMPOSE, "-f", "compose.checks.yaml", "--env-file", ".env.example",
        "--project-name", project,
    ]
    if os.environ.get("COMPOSE_BUILD_CACHE"):
        compose += ["-f", "compose.ci.yaml"]
    cleanup = [*compose, "--profile", "checks", "down", "--volumes", "--rmi", "local"]
    try:
        yield compose
    except (subprocess.CalledProcessError, RuntimeError, KeyboardInterrupt):
        run([*compose, "logs", "--tail", "60", "app", "db"], check=False)
        run(cleanup, check=False)
        raise
    else:
        run(cleanup)


def service(compose, name, *command):
    run([*compose, "run", "--build", "--no-deps", "--rm", "-T", name, *command])


def start(compose, *, build=False, recreate=False):
    options = ["--build"] if build else []
    if recreate:
        options.append("--force-recreate")
    run([*compose, "up", *options, "--wait", "--wait-timeout", "150", "db", "app"])


def seed(compose, *, build=False):
    run([*compose, "up", "--wait", "--wait-timeout", "150", "db"])
    build_options = ["--build"] if build else []
    run([
        *compose, "run", *build_options, "--no-deps", "--rm", "-T", "app",
        "--spring.profiles.active=demo,demo-seed",
        "--spring.main.web-application-type=none",
    ])


def baseline_installed_at(compose):
    installed_at = run(
        [
            *compose, "exec", "-T", "db", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
            "-U", "service_requests", "-d", "service_requests", "-c",
            "SELECT installed_on FROM service_requests.flyway_schema_history "
            "WHERE version = '1' AND success",
        ],
        capture=True,
    )
    if not installed_at:
        raise RuntimeError("Flyway did not apply migration V1")
    return installed_at


def request_snapshot(compose):
    # Compare persisted demo request, audit and idempotency records without displaying their data.
    snapshot = run(
        [
            *compose, "exec", "-T", "db", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
            "-U", "service_requests", "-d", "service_requests", "-c",
            "SELECT count(*) FILTER (WHERE i.operation = 'create') || ':' || "
            "count(*) FILTER (WHERE i.operation = 'assign') || ':' || "
            "count(*) FILTER (WHERE i.operation = 'reassign') || ':' || "
            "count(*) FILTER (WHERE i.operation = 'accept') || ':' || "
            "count(*) FILTER (WHERE i.operation = 'refuse') || ':' || "
            "count(*) FILTER (WHERE i.operation = 'comment') || ':' || "
            "count(*) FILTER (WHERE i.operation = 'approve_due') || ':' || md5(string_agg("
            "(to_jsonb(r) || jsonb_build_object('event', to_jsonb(e), 'intent', to_jsonb(i)))::text,"
            "'|' ORDER BY r.id, e.id)) "
            "FROM service_requests.requests r "
            "JOIN service_requests.request_events e ON e.request_id = r.id "
            "JOIN service_requests.idempotency_records i ON i.request_id = r.id AND i.event_id = e.id; "
            "SELECT md5(string_agg(to_jsonb(c)::text, '|' ORDER BY c.id)) "
            "FROM service_requests.clarification_intervals c; "
            "SELECT md5(string_agg(to_jsonb(v)::text, '|' ORDER BY v.id)) "
            "FROM service_requests.result_revisions v; "
            "SELECT md5(string_agg(to_jsonb(c)::text, '|' ORDER BY c.id)) "
            "FROM service_requests.comments c; "
            "SELECT md5(string_agg(to_jsonb(d)::text, '|' ORDER BY d.id)) "
            "FROM service_requests.deadline_proposals d",
        ],
        capture=True,
    )
    lines = snapshot.splitlines()
    if len(lines) != 5 or not all(lines):
        raise RuntimeError("The workflow did not persist request and audit records")
    counts, _, _ = lines[0].rpartition(":")
    created, assigned, reassigned, accepted, refused, comments, approvals = map(int, counts.split(":"))
    if created < 2:
        raise RuntimeError("Creation and assignment flows did not persist their data")
    if assigned < 1 or reassigned < 1:
        raise RuntimeError("Assignment or reassignment did not persist its data")
    if accepted < 1:
        raise RuntimeError("Acceptance did not persist its data")
    if refused < 1 or comments < 2:
        raise RuntimeError("Refusal or discussion did not persist its data")
    if approvals < 1:
        raise RuntimeError("Deadline agreement did not persist its data")
    return snapshot


def assignment_before_restart(compose):
    stored = run(
        [
            *compose, "exec", "-T", "db", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
            "-U", "service_requests", "-d", "service_requests", "-c",
            "SELECT r.id, i.key, i.event_id, e.details ->> 'newAssigneeId', r.version "
            "FROM service_requests.idempotency_records i "
            "JOIN service_requests.request_events e ON i.event_id = e.id "
            "JOIN service_requests.requests r ON i.request_id = r.id "
            "JOIN service_requests.users u ON i.actor_id = u.id "
            "WHERE i.operation = 'assign' AND u.username = 'manager.it' AND r.version > 2 "
            "ORDER BY e.sequence_no LIMIT 1",
        ],
        capture=True,
    )
    expected = stored.split("|")
    if len(expected) != 5:
        raise RuntimeError("No demo assignment followed by reassignment for the restart check")
    return expected


def acceptance_before_restart(compose):
    stored = run(
        [
            *compose, "exec", "-T", "db", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
            "-U", "service_requests", "-d", "service_requests", "-c",
            "SELECT r.id, i.key, i.event_id, r.result_id, r.version "
            "FROM service_requests.idempotency_records i "
            "JOIN service_requests.requests r ON i.request_id = r.id "
            "JOIN service_requests.users u ON i.actor_id = u.id "
            "WHERE i.operation = 'accept' AND u.username = 'requester' AND r.status = 'ACCEPTED' "
            "ORDER BY r.id LIMIT 1",
        ],
        capture=True,
    )
    expected = stored.split("|")
    if len(expected) != 5:
        raise RuntimeError("No demo acceptance for the restart check")
    return expected


def discussion_before_restart(compose):
    stored = run(
        [
            *compose, "exec", "-T", "db", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
            "-U", "service_requests", "-d", "service_requests", "-c",
            "SELECT r.id, r.version, f.key, f.event_id, "
            "encode(convert_to(r.refusal_reason, 'UTF8'), 'hex'), "
            "i.key, i.event_id, c.id, encode(convert_to(c.comment_text, 'UTF8'), 'hex') "
            "FROM service_requests.comments c "
            "JOIN service_requests.requests r ON r.id = c.request_id "
            "JOIN service_requests.idempotency_records i ON i.request_id = r.id "
            "AND i.entity_id = c.id AND i.operation = 'comment' "
            "JOIN service_requests.idempotency_records f ON f.request_id = r.id "
            "AND f.operation = 'refuse' AND f.actor_id = i.actor_id "
            "JOIN service_requests.users u ON i.actor_id = u.id "
            "WHERE r.status = 'REFUSED' AND c.visibility = 'INTERNAL' "
            "AND u.username = 'manager.it' ORDER BY c.id LIMIT 1",
        ],
        capture=True,
    )
    fields = stored.split("|")
    if len(fields) != 9:
        raise RuntimeError("No demo refusal with internal discussion for the restart check")
    return fields


def verify_action_replay(compose, expected, username, action, field, submitted_version):
    request_id, key, event_id, target, current_version = expected
    replay = verify_replay(
        compose, request_id, key, event_id, current_version, username, f"actions/{action}",
        {field: target, "expectedVersion": submitted_version},
    )
    return replay["request"]


def deadline_before_restart(compose):
    stored = run(
        [
            *compose, "exec", "-T", "db", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
            "-U", "service_requests", "-d", "service_requests", "-c",
            "SELECT r.id, r.version, a.key, a.event_id, i.key, i.event_id, p.id, "
            "e.details ->> 'previousDueAt', e.details ->> 'newDueAt', "
            "encode(convert_to(p.reason, 'UTF8'), 'hex') "
            "FROM service_requests.deadline_proposals p "
            "JOIN service_requests.requests r ON r.id = p.request_id "
            "JOIN service_requests.idempotency_records i ON i.request_id = r.id "
            "AND i.entity_id = p.id AND i.operation = 'propose_due' "
            "JOIN service_requests.request_events e ON e.request_id = r.id "
            "AND e.proposal_id = p.id AND e.type = 'DUE_APPROVED' "
            "JOIN service_requests.idempotency_records a ON a.event_id = e.id "
            "JOIN service_requests.services s ON s.id = r.service_id "
            "WHERE r.status = 'ACCEPTED' AND s.code = 'TRANSPORT' ORDER BY e.sequence_no LIMIT 1",
        ],
        capture=True,
    )
    fields = stored.split("|")
    if len(fields) != 10:
        raise RuntimeError("No demo transport agreement for the restart check")
    return fields


def verify_deadline_replay(compose, stored):
    request_id, version, approve_key, approve_event, propose_key, propose_event, proposal, first, due, reason = stored
    approved = verify_action_replay(
        compose, (request_id, approve_key, approve_event, proposal, version),
        "requester", "approve_due", "proposalId", 3,
    )
    proposed = verify_replay(
        compose, request_id, propose_key, propose_event, version, "manager.transport", "actions/propose_due",
        {"expectedVersion": 2, "proposedDueAt": due, "reason": bytes.fromhex(reason).decode("utf-8")},
    )
    if (
        proposed.get("entityId") != proposal
        or proposed["request"].get("proposal", {}).get("status") != "APPROVED"
        or approved.get("requestedDueAt") != first
        or approved.get("initialPromisedDueAt") != first
        or approved.get("currentDueAt") != due
        or approved.get("effectiveDueAt") != due
        or approved.get("dueKind") != "PROMISED"
        or approved.get("status") != "ACCEPTED"
    ):
        raise RuntimeError("The agreed deadline or original proposal changed after restart")


def verify_discussion_replay(compose, stored):
    request_id, version, refusal_key, refusal_event, reason_hex, comment_key, comment_event, comment_id, text_hex = stored
    reason = bytes.fromhex(reason_hex).decode("utf-8")
    refused = verify_action_replay(
        compose, (request_id, refusal_key, refusal_event, reason, version),
        "manager.it", "refuse", "reason", int(version) - 1,
    )
    comment = verify_replay(
        compose, request_id, comment_key, comment_event, version, "manager.it", "comments",
        {"text": bytes.fromhex(text_hex).decode("utf-8"), "visibility": "INTERNAL"},
    )
    if refused.get("status") != "REFUSED" or refused.get("refusalReason") != reason:
        raise RuntimeError("The refusal changed after restart")
    if comment.get("entityId") != comment_id or comment["request"].get("status") != "REFUSED":
        raise RuntimeError("The internal comment replay changed after restart")


def verify_replay(compose, request_id, key, event_id, current_version, username, endpoint, payload):
    address = run([*compose, "port", "app", "8080"], capture=True)
    if not address.startswith("127.0.0.1:"):
        raise RuntimeError("The isolated app has no loopback address")
    browser = build_opener(ProxyHandler({}), HTTPCookieProcessor())

    def api(path, body=None, headers=None):
        data = json.dumps(body).encode("utf-8") if body is not None else None
        headers = {"Content-Type": "application/json", **(headers or {})}
        with browser.open(Request(f"http://{address}{path}", data, headers), timeout=10) as reply:
            if reply.status != 200:
                raise RuntimeError(f"Unexpected HTTP status during the {endpoint} restart check")
            return json.load(reply)

    try:
        token = api("/api/auth/csrf")["token"]
        api(
            "/api/auth/login",
            {"username": username, "password": "Demo-T02-2026!"},
            {"X-CSRF-Token": token},
        )
        token = api("/api/auth/csrf")["token"]
        replay = api(
            f"/api/requests/{request_id}/{endpoint}",
            payload,
            {"X-CSRF-Token": token, "Idempotency-Key": key},
        )
    except (URLError, ValueError, KeyError) as error:
        raise RuntimeError(f"Could not replay the demo {endpoint} after restart") from error
    if (
        replay.get("requestId") != request_id
        or replay.get("eventId") != event_id
        or replay.get("replayed") is not True
        or replay.get("request", {}).get("version") != int(current_version)
    ):
        raise RuntimeError(f"{endpoint} replay after restart returned a different effect or version")
    return replay


def smoke(compose):
    start(compose, build=True)
    installed_at = baseline_installed_at(compose)
    identify_database = [*compose, "ps", "--quiet", "db"]
    database_id = run(identify_database, capture=True)
    seed(compose)
    service(compose, "e2e")
    requests_before = request_snapshot(compose)
    seed(compose)
    if request_snapshot(compose) != requests_before:
        raise RuntimeError("Repeating the demo seed changed request, audit or idempotency records")
    assignment = assignment_before_restart(compose)
    acceptance = acceptance_before_restart(compose)
    discussion = discussion_before_restart(compose)
    deadline = deadline_before_restart(compose)
    run([*compose, "stop", "db"])
    verify_health(compose, "liveness", "200", "UP")
    verify_health(compose, "readiness", "503", "DOWN")
    start(compose, recreate=True)
    if run(identify_database, capture=True) == database_id:
        raise RuntimeError("The PostgreSQL container was not recreated")
    if baseline_installed_at(compose) != installed_at:
        raise RuntimeError("Flyway history changed after recreating the containers")
    verify_action_replay(compose, assignment, "manager.it", "assign", "assigneeId", 1)
    accepted = verify_action_replay(
        compose, acceptance, "requester", "accept", "resultId", int(acceptance[4]) - 1
    )
    if accepted.get("status") != "ACCEPTED" or (accepted.get("result") or {}).get("id") != acceptance[3]:
        raise RuntimeError("The accepted result changed after restart")
    verify_discussion_replay(compose, discussion)
    verify_deadline_replay(compose, deadline)
    if request_snapshot(compose) != requests_before:
        raise RuntimeError("Request, audit or idempotency records changed after restart")
    print("Smoke passed: SPA, readiness, Flyway, repeat seed, durable workflow records and mutation replay", flush=True)


def verify_health(compose, endpoint, expected_code, expected_status):
    output = run(
        [
            *compose, "exec", "-T", "app", "curl", "--silent", "--show-error",
            "--max-time", "10", "--write-out", "\n%{http_code}",
            f"http://127.0.0.1:8080/actuator/health/{endpoint}",
        ],
        capture=True,
    )
    body, _, code = output.rpartition("\n")
    try:
        health = json.loads(body)
    except json.JSONDecodeError as error:
        raise RuntimeError(f"{endpoint} returned an invalid health response") from error
    if not isinstance(health, dict) or code != expected_code or health.get("status") != expected_status:
        raise RuntimeError(f"Unexpected {endpoint} result after stopping PostgreSQL: {output}")


def verify(compose):
    service(compose, "frontend-check")
    service(compose, "backend-integration")
    smoke(compose)


CHECK_STEPS = {
    "format-check": (
        ("frontend-check", "npm", "run", "format:check"),
        ("backend-check", "mvn", "-B", "-ntp", "spotless:check"),
    ),
    "lint": (
        ("frontend-check", "npm", "run", "lint"),
        ("backend-check", "mvn", "-B", "-ntp", "test-compile"),
    ),
    "typecheck": (("frontend-check", "npm", "run", "typecheck"),),
    "unit": (
        ("frontend-check", "npm", "test"),
        ("backend-check", "mvn", "-B", "-ntp", "test"),
    ),
    "integration": (("backend-integration",),),
    "e2e": (("e2e",),),
    "benchmark": (("k6",),),
}


def run_check(compose, command):
    if command == "verify":
        verify(compose)
    elif command == "smoke":
        smoke(compose)
    else:
        if command in {"e2e", "benchmark"}:
            start(compose, build=True)
        if command == "e2e":
            seed(compose)
        for step in CHECK_STEPS[command]:
            service(compose, *step)


def main():
    checks = [*CHECK_STEPS, "smoke", "verify"]
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("command", choices=["up", "down", "build", "logs", "seed", *checks])
    command = cli.parse_args().command

    try:
        if command in checks:
            with isolated_project() as compose:
                run_check(compose, command)
        elif command == "up":
            start(COMPOSE, build=True)
        elif command == "seed":
            seed(COMPOSE, build=True)
        else:
            args = ["logs", "--tail", "100"] if command == "logs" else [command]
            run([*COMPOSE, *args])
    except subprocess.CalledProcessError as error:
        if error.stderr:
            print(error.stderr.rstrip(), file=sys.stderr)
        print(f"Command failed with exit code {error.returncode}", file=sys.stderr)
        return error.returncode
    except (OSError, RuntimeError) as error:
        print(str(error), file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130
    return 0


if __name__ == "__main__":
    sys.exit(main())
