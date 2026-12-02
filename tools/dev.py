"""Build and verify the service using the same containers locally and in CI."""

import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import subprocess
import sys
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
            "SELECT count(*) || ':' || md5(string_agg("
            "(to_jsonb(r) || jsonb_build_object('event', to_jsonb(e), 'intent', to_jsonb(i)))::text,"
            "'|' ORDER BY r.id, e.id)) "
            "FROM service_requests.requests r "
            "JOIN service_requests.request_events e ON e.request_id = r.id "
            "JOIN service_requests.idempotency_records i ON i.request_id = r.id AND i.event_id = e.id "
            "WHERE i.operation = 'create'",
        ],
        capture=True,
    )
    count, _, digest = snapshot.partition(":")
    if not digest or int(count) < 2:
        raise RuntimeError("The two request creation flows did not persist their data")
    return snapshot


def smoke(compose):
    start(compose, build=True)
    installed_at = baseline_installed_at(compose)
    identify_database = [*compose, "ps", "--quiet", "db"]
    database_id = run(identify_database, capture=True)
    seed(compose)
    service(compose, "e2e")
    requests_before = request_snapshot(compose)
    run([*compose, "stop", "db"])
    verify_health(compose, "liveness", "200", "UP")
    verify_health(compose, "readiness", "503", "DOWN")
    start(compose, recreate=True)
    if run(identify_database, capture=True) == database_id:
        raise RuntimeError("The PostgreSQL container was not recreated")
    if baseline_installed_at(compose) != installed_at:
        raise RuntimeError("Flyway history changed after recreating the containers")
    if request_snapshot(compose) != requests_before:
        raise RuntimeError("Request, audit or idempotency records changed after restart")
    print("Smoke passed: SPA, readiness, Flyway and durable request records", flush=True)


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
