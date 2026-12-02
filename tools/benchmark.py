"""Run or independently evaluate the S01-R3 AC14 profile on a disposable Compose volume."""

import argparse
from collections import Counter, defaultdict
from contextlib import contextmanager
from datetime import datetime, timezone
import gzip
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import subprocess
import sys
from threading import Event, Thread
from uuid import uuid4

from dev import ROOT, isolated_project, run, start


SQL_DIR = ROOT / "tools/k6"
CATALOG = ROOT / "backend/src/main/resources/demo/access-catalog.sql"
LIMITS = {"list": (200, 400, 50), "detail": (150, 400, 30),
          "overview": (100, 800, 10), "write": (100, 600, 10)}
ROLES = {"REQUESTER": 8, "EXECUTOR": 4, "SERVICE_MANAGER": 4, "ORG_MANAGER": 4}
STATES = {"NEW", "IN_PROGRESS", "WAITING_CLARIFICATION", "WAITING_ACCEPTANCE", "ACCEPTED", "REFUSED"}
WRITE_EVENTS = {
    "assign": ("ASSIGNED", "IN_PROGRESS"), "answer": ("CLARIFICATION_ANSWERED", "IN_PROGRESS"),
    "ask": ("CLARIFICATION_ASKED", "WAITING_CLARIFICATION"),
    "submit_result": ("RESULT_SUBMITTED", "WAITING_ACCEPTANCE"), "comment": ("COMMENT_ADDED", None),
}
STEADY_GROUPS = {
    "list": "list",
    "detail": "detail",
    "overview.OPEN": "overview",
    "overview.COMPLETED": "overview",
    "overview.LATE_COMPLETED": "overview",
    **dict.fromkeys(WRITE_EVENTS, "write"),
}
HTTP_OPERATIONS = set(STEADY_GROUPS) | {"history"}


def utc_now():
    return datetime.now(timezone.utc).isoformat()


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def load(path):
    if path.exists():
        return json.loads(path.read_text(encoding="utf-8"))
    with gzip.open(str(path) + ".gz", "rt", encoding="utf-8") as file:
        return json.load(file)


def capture(command, *, sql=None):
    completed = subprocess.run(
        command, cwd=ROOT, input=sql, capture_output=True, encoding="utf-8", errors="replace"
    )
    if completed.returncode:
        raise RuntimeError(f"{subprocess.list2cmdline(command)}: {completed.stderr.strip()}")
    return (completed.stdout or completed.stderr).strip()


def psql(compose, sql):
    return capture(
        [*compose, "exec", "-T", "db", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
         "-U", "service_requests", "-d", "service_requests"],
        sql="SET search_path = service_requests, public;\n" + sql + "\n",
    )


def script(name):
    return (SQL_DIR / name).read_text(encoding="utf-8")


def container_id(compose, name):
    return capture([*compose, "ps", "-q", name])


def stats(*containers):
    return [json.loads(line) for line in capture(
        ["docker", "stats", "--no-stream", "--format", "{{json .}}", *containers]
    ).splitlines()]


@contextmanager
def monitor(compose, output, app, db, load_name):
    stopped = Event()

    def collect():
        with (output / "telemetry.ndjson").open("w", encoding="utf-8") as file:
            while not stopped.is_set():
                start_at = utc_now()
                try:
                    running = capture(["docker", "ps", "-q", "--filter", f"name=^/{load_name}$"])
                    point = {"utc": start_at, "containers": stats(app, db, *running.splitlines()),
                             "postgres": json.loads(psql(compose, script("telemetry.sql")))}
                except (RuntimeError, ValueError) as error:
                    point = {"utc": start_at, "error": str(error)}
                file.write(json.dumps(point) + "\n")
                file.flush()
                stopped.wait(8)

    thread = Thread(target=collect, name="t09-telemetry")
    thread.start()
    try:
        yield
    finally:
        stopped.set()
        thread.join()


def metadata(compose, mode, app, db, fixture):
    host = {"platform": platform.platform(), "logicalCpus": os.cpu_count(), "python": platform.python_version()}
    if sys.platform == "win32":
        host.update(json.loads(capture([
            "powershell", "-NoProfile", "-Command",
            "$os=Get-CimInstance Win32_OperatingSystem; $cpu=Get-CimInstance Win32_Processor; "
            "@{cpu=$cpu.Name; cores=$cpu.NumberOfCores; ramKiB=$os.TotalVisibleMemorySize} | ConvertTo-Json -Compress",
        ])))
    elif Path("/proc/meminfo").is_file():
        host["memory"] = Path("/proc/meminfo").read_text().splitlines()[0]
        host["cpu"] = next((line.split(":", 1)[1].strip()
                            for line in Path("/proc/cpuinfo").read_text().splitlines()
                            if line.startswith("model name")), platform.processor())
    return {
        "mode": mode, "capturedAt": utc_now(), "revision": capture(["git", "rev-parse", "HEAD"]),
        "applicationDiff": capture(["git", "diff", "HEAD", "--name-only", "--", "backend", "frontend", "Dockerfile"]),
        "fixtureSha256": hashlib.sha256(fixture.read_bytes()).hexdigest(),
        "host": host, "engine": json.loads(capture(["docker", "info", "--format",
            '{"os":{{json .OperatingSystem}},"kernel":{{json .KernelVersion}},'
            '"cores":{{.NCPU}},"memoryBytes":{{.MemTotal}},"version":{{json .ServerVersion}}}'])),
        "docker": json.loads(capture(["docker", "version", "--format", "{{json .}}"])),
        "compose": capture(["docker", "compose", "version"]),
        "limits": {name: json.loads(capture(["docker", "inspect", "--format",
            '{"image":{{json .Image}},"nanoCpus":{{.HostConfig.NanoCpus}},"memoryBytes":{{.HostConfig.Memory}}}',
            container])) for name, container in (("app", app), ("db", db))},
        "profile": "demo; PostgreSQL ApplicationName=t09_app; default Hikari; same Docker bridge; loopback host port",
        "java": capture([*compose, "exec", "-T", "app", "java", "-XshowSettings:vm", "-version"]),
        "postgres": psql(compose, "SELECT version(); SHOW shared_buffers; SHOW work_mem; SHOW max_connections; "
                          "SHOW shared_preload_libraries; SHOW track_io_timing;").splitlines(),
        "backgroundBefore": [{k: entry[k] for k in ("CPUPerc", "MemUsage")} for entry in stats()
                             if not entry["ID"].startswith((app[:12], db[:12]))],
        "seed": "t09-v1, reference date 2026-12-01T00:00:00Z",
        "seconds": {"warmup": 30, "steady": 180, "cooldown": 30},
        "measurementClock": "k6 constant-vus scenario.progress (Go monotonic time.Since)",
        "migrations": json.loads(psql(compose, """
            SELECT json_agg(json_build_object('version', version, 'checksum', checksum) ORDER BY installed_rank)
            FROM flyway_schema_history WHERE success;""")),
    }


def seed_errors(before):
    distribution = before["distribution"]
    checks = [
        (before["requests"] == 5000 and sum(row["count"] for row in distribution) == 5000, "seed size"),
        ({row["status"] for row in distribution} == STATES, "seed statuses"),
        ({row["service_code"] for row in distribution} == {"IT_SUPPORT", "TRANSPORT"}, "seed services"),
        (len({row["project_id"] for row in distribution}) >= 2, "seed projects"),
        (before["roles"] == ROLES, "seed roles"),
        (all(before[name] > 0 for name in ("initialPromises", "rescheduled", "openLate",
                                         "terminalLate", "terminalOnTime", "history")), "seed diversity"),
        (before["clarification"]["total"] > before["clarification"]["open"] > 0, "seed clarifications"),
        (set(before["comments"]) == {"PUBLIC", "INTERNAL"} and all(before["comments"].values()), "seed comments"),
        (not any(before[name] for name in ("invalid", "changedRows", "changedSeedEvents",
                                           "unreceiptedEvents", "receipts")), "seed integrity"),
    ]
    return [message for ok, message in checks if not ok]


def k6(compose, output, mode, name):
    command = [*compose, "run", "--no-deps", "--rm", "-T", "-e", f"T09_MODE={mode}",
               "--name", name, "--volume", f"{output.as_posix()}:/evidence", "k6", "run", "--quiet",
               "--out", f"json=/evidence/{mode}.ndjson.gz", "/scripts/benchmark.js"]
    print(subprocess.list2cmdline(command), flush=True)
    with (output / f"{mode}.log").open("wb") as file:
        return subprocess.run(command, cwd=ROOT, stdout=file, stderr=subprocess.STDOUT).returncode


def in_scope(actor, row):
    match actor["role"]:
        case "REQUESTER":
            return row["author"] == actor["id"]
        case "EXECUTOR":
            return row["assignee"] == actor["id"] and row["service"] == actor["service_code"]
        case "SERVICE_MANAGER":
            return row["service"] == actor["service_code"]
        case _:
            return True


def prepare_sessions(output, fixture):
    sessions = []
    list_fields = ("id", "creator", "service", "project", "currentDue", "requested", "terminalLate", "status", "writer")
    for actor in fixture["actors"]:
        scoped = [row for row in fixture["rows"] if in_scope(actor, row)]
        stable = [row for row in scoped if not row["writer"]]
        # A deterministic sample of immutable targets, including the ACL probe.
        access_row = next((row for row in stable if row["status"] == "IN_PROGRESS"), None)
        if access_row is None:
            raise RuntimeError(f"No immutable in-progress target for VU {actor['vu']}")
        outside = next((row["id"] for row in fixture["rows"] if not row["writer"] and not in_scope(actor, row)), None)
        sessions.append({
            "actor": actor,
            "readRows": [{name: row[name] for name in list_fields} for row in scoped],
            "stableRows": [access_row, *stable[(actor["vu"] * 13) % 17::17]],
            "writeRows": sorted(
                ({name: value for name, value in row.items() if name != "events"}
                 for row in scoped if row["writer"] == actor["vu"]),
                key=lambda row: row["slot"],
            ),
            "outside": outside,
        })
    (output / "sessions.json").write_text(json.dumps(sessions, separators=(",", ":")), encoding="utf-8")


def run_profile(mode, output):
    output.mkdir(parents=True)
    with isolated_project() as compose:
        compose += ["-f", "compose.benchmark.yaml"]
        start(compose, build=True)
        psql(compose, "BEGIN;\n" + CATALOG.read_text(encoding="utf-8") + script("seed.sql"))
        before = json.loads(psql(compose, script("integrity.sql")))
        save(output / "before.json", before)
        if problems := seed_errors(before):
            raise RuntimeError(f"Dataset checks failed: {', '.join(problems)}")
        fixture = output / "fixture.json"
        fixture.write_bytes((psql(compose, script("fixture.sql")) + "\n").encode("utf-8"))
        prepare_sessions(output, load(fixture))
        app, db = (container_id(compose, name) for name in ("app", "db"))
        environment = metadata(compose, mode, app, db, fixture)
        environment["k6"] = capture([*compose, "run", "--no-deps", "--rm", "-T", "k6", "version"])
        environment["k6CgroupLimits"] = capture([
            *compose, "run", "--no-deps", "--rm", "-T", "--entrypoint", "/bin/sh", "k6",
            "-c", "cat /sys/fs/cgroup/cpu.max /sys/fs/cgroup/memory.max",
        ]).splitlines()
        environment["snapshot"] = json.loads(psql(compose, script("telemetry.sql")))
        save(output / "environment.json", environment)
        psql(compose, "SELECT pg_stat_statements_reset();")
        load_name = f"service-requests-t09-{uuid4().hex[:12]}"
        with monitor(compose, output, app, db, load_name):
            load_code = k6(compose, output, mode, load_name)
        save(output / "postgres-after.json", json.loads(psql(compose, script("telemetry.sql"))))
        statements = psql(compose, """
            SELECT coalesce(json_agg(s), '[]'::json) FROM (
                SELECT query, calls, rows, total_exec_time, mean_exec_time, max_exec_time,
                       shared_blks_hit, shared_blks_read, temp_blks_read, temp_blks_written
                FROM pg_stat_statements ORDER BY total_exec_time DESC, query
            ) s;""")
        save(output / "statements.json", json.loads(statements))
        access_code = k6(compose, output, "access", load_name + "-access")
        save(output / "exit-codes.json", {"load": load_code, "access": access_code})
        save(output / "after.json", json.loads(psql(compose, script("integrity.sql"))))
        (output / "plans.txt").write_text(psql(compose, script("plans.sql")) + "\n", encoding="utf-8")
        result = evaluate(output, mode)
        save(output / "summary.json", result)
        print(json.dumps(result, indent=2), flush=True)
        return 0 if result["verdict"] == "PASS" else 1


def points(path):
    if not path.is_file():
        return
    with gzip.open(path, "rt", encoding="utf-8") as file:
        for line in file:
            entry = json.loads(line)
            if entry["type"] == "Point":
                yield entry["metric"], entry["data"]


def percentile(sorted_values, percent):
    if not sorted_values:
        return None
    rank = (len(sorted_values) - 1) * percent / 100
    low, high = math.floor(rank), math.ceil(rank)
    return round(sorted_values[low] + (sorted_values[high] - sorted_values[low]) * (rank - low), 3)


def metrics(attempts, total, seconds):
    durations = sorted(attempt["value"] for attempt in attempts)
    outcomes = Counter(attempt["tags"]["outcome"] for attempt in attempts)
    return {
        "attempts": len(durations), "sharePct": len(durations) * 100 / max(total, 1),
        "attemptsPerSecond": len(durations) / seconds if seconds else None,
        "httpErrorPct": outcomes["unexpected"] * 100 / max(len(durations), 1),
        "badContent": outcomes["bad_content"],
        "errorCauses": dict(Counter(f"{a['tags']['status']} {a['tags'].get('code', '')}".strip()
                                    for a in attempts if a["tags"]["outcome"] == "unexpected")),
        **{f"p{p}Ms": percentile(durations, p) for p in (50, 95, 99)},
    }


def verify_writes(attempts, fixture, before, after):
    writes = {a["tags"]["key"]: a["tags"] for a in attempts
              if a["tags"]["operation"] == "write" and a["tags"]["outcome"] == "ok"}
    receipts = {receipt["key"]: receipt for receipt in after["receipts"]}
    if set(writes) != set(receipts):
        return ["successful write keys differ from PostgreSQL receipts"]
    problems = []
    by_id = {row["id"]: row for row in fixture["rows"]}
    actors = {str(actor["vu"]): actor for actor in fixture["actors"]}
    transitions = 0
    for key, sample in writes.items():
        row, actor, receipt = by_id[sample["target"]], actors[sample["vu"]], receipts[key]
        action = sample["endpoint"]
        event, status = WRITE_EVENTS[action]
        transitions += action != "comment"
        entity = sample["entity"] or None
        visibility = "INTERNAL" if action == "comment" and actor["role"] != "REQUESTER" else "PUBLIC"
        if not (row["writer"] == actor["vu"] and row["action"] == action and receipt["unchanged"]
                and receipt["request"] == row["id"] and receipt["actor"] == actor["id"]
                and receipt["event"] == sample["event"] and receipt["type"] == event and receipt["childConsistent"]
                and receipt["entity"] == entity and receipt["visibility"] == visibility
                and receipt["status"] == (status or row["status"])
                and receipt["version"] == row["version"] + (action != "comment")
                and receipt["assignee"] == (row["targetAssignee"] if action == "assign" else row["assignee"])
                and (not entity or receipt["child"] == entity)
                and (action == "assign" or receipt["text"] ==
                     f"Synthetic benchmark action {actor['vu']}/{row['slot']}")):
            problems.append(f"write receipt mismatch for {key}")
    if not (after["requests"] == 5000 and after["invalid"] == 0 and after["changedSeedEvents"] == 0
            and after["unreceiptedEvents"] == 0 and after["distinctMutatedRequests"] == len(writes)
            and len(after["receipts"]) == len(writes) and after["changedRows"] == transitions
            and after["history"] == before["history"] + len(writes)):
        problems.append("post-run registry, version, history, or uniqueness invariant")
    return problems


def evaluate(output, mode):
    raw = defaultdict(list)
    for name, point in points(output / f"{mode}.ndjson.gz"):
        if name in {"t09_attempt_ms", "t09_auth"} or (
            name == "http_reqs" and point["tags"].get("name") in HTTP_OPERATIONS
        ):
            raw[name].append(point)
    all_attempts = raw["t09_attempt_ms"]
    measure = mode == "measure"
    steady = [a for a in all_attempts if a["tags"]["phase"] == ("steady" if measure else "smoke")]
    seconds = 180 if measure else None
    groups, endpoints = defaultdict(list), defaultdict(list)
    participation = defaultdict(lambda: defaultdict(list))
    for attempt in all_attempts:
        t = attempt["tags"]
        participation[t["vu"]][t["phase"]].append(int(t["second"]))
    invalid_endpoints = set()
    for attempt in steady:
        tags = attempt["tags"]
        endpoint = tags["endpoint"]
        group = STEADY_GROUPS.get(endpoint) if measure else tags["operation"]
        if group != tags["operation"]:
            invalid_endpoints.add(endpoint)
        if group is not None:
            groups[group].append(attempt)
        endpoints[endpoint].append(attempt)
    overall = metrics(steady, len(steady), seconds)
    by_operation = {group: metrics(groups[group], len(steady), seconds) for group in LIMITS}
    by_endpoint = {name: metrics(attempts, len(steady), seconds) for name, attempts in sorted(endpoints.items())}
    before, after = load(output / "before.json"), load(output / "after.json")
    problems = seed_errors(before)
    if invalid_endpoints:
        problems.append(f"AC14 endpoint group mismatch: {', '.join(sorted(invalid_endpoints))}")
    if any(load(output / "exit-codes.json").values()):
        problems.append("k6 load or ACL command failed")
    vus = {str(vu) for vu in range(1, 21)}
    logged = {p["tags"]["vu"] for p in raw["t09_auth"]
              if p["value"] == 1 and (not measure or int(p["tags"]["elapsed"]) < 30000)}
    if logged != vus or set(participation) != vus or len(raw["t09_auth"]) != 20:
        problems.append("20 independent authorizations and participation were not confirmed")
    if len(all_attempts) != sum(p["value"] for p in raw["http_reqs"]):
        problems.append("HTTP request and classified attempt totals differ")
    if measure and any(not math.isfinite(a["value"]) or a["value"] < 0
                       or a["tags"].get("clock") != "constant-vus-progress" for a in all_attempts):
        problems.append("invalid or unverified measurement clock")
    for vu, phases in participation.items():
        if measure:
            if (not phases["warmup"] or not phases["cooldown"] or
                {(s - 30) // 30 for s in phases["steady"]} != set(range(6))):
                problems.append(f"no continuous participation evidence for VU {vu}")
        elif len(phases["smoke"]) != 10:
            problems.append(f"incomplete ten-operation smoke cycle for VU {vu}")
    access = [point for name, point in points(output / "access.ndjson.gz") if name == "t09_access"]
    if ({p["tags"]["vu"] for p in access} != vus or len(access) != 84
        or any(p["value"] != 1 for p in access)):
        problems.append("access or deliberate stale-version controls incomplete or failed")
    if overall["badContent"] or (measure and overall["httpErrorPct"] >= 1):
        problems.append("overall steady response contents or error rate")
    for group, (minimum, p95, share) in LIMITS.items():
        m = by_operation[group]
        if measure and (m["attempts"] < minimum or abs(m["sharePct"] - share) > 5
                        or m["p95Ms"] is None or m["p95Ms"] > p95 or m["httpErrorPct"] >= 1):
            problems.append(f"AC14 size, mix, latency or error threshold for {group}")
    if not measure and any(a["tags"]["outcome"] != "ok" for a in all_attempts):
        problems.append("smoke operation returned an error or incorrect contents")
    fixture = load(output / "fixture.json")
    problems.extend(verify_writes(all_attempts, fixture, before, after))
    return {
        "verdict": "FAIL" if problems else "PASS", "issues": problems, "profile": mode,
        "overall": overall, "operations": by_operation, "endpoints": by_endpoint,
        "phases": dict(Counter(a["tags"]["phase"] for a in all_attempts)),
        "participation": {vu: {phase: {"firstSecond": min(values), "lastSecond": max(values),
                                     "attempts": len(values)}
                               for phase, values in phases.items() if values} for vu, phases in participation.items()},
        "aclChecks": dict(Counter(p["tags"]["name"] for p in access)),
        "writesAudited": len(after["receipts"]),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["smoke", "measure", "evaluate"])
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    output = args.output.resolve()
    try:
        if args.command == "evaluate":
            result = evaluate(output, load(output / "environment.json")["mode"])
            print(json.dumps(result, indent=2))
            return 0 if result["verdict"] == "PASS" else 1
        return run_profile(args.command, output)
    except (OSError, ValueError, RuntimeError) as error:
        print(str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
