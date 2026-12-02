import { sleep } from "k6";
import { Rate, Trend } from "k6/metrics";
import exec from "k6/execution";
import http from "k6/http";
import { SharedArray } from "k6/data";
import { randomBytes } from "k6/crypto";

const fixture = new SharedArray("benchmark fixture by session", () => JSON.parse(open("/evidence/sessions.json")));
const mode = __ENV.T09_MODE;
const base = __ENV.APP_URL;
const attempts = new Trend("t09_attempt_ms", true);
const auth = new Rate("t09_auth");
const controls = new Rate("t09_access");
const phases = { warmup: 30, steady: 180, cooldown: 30 };
const durationSeconds = phases.warmup + phases.steady + phases.cooldown;
// In the pinned constant-vus executor, progress uses time.Since on its monotonic start.
const elapsedMs = () => exec.scenario.progress * durationSeconds * 1000;

export const options = {
  noCookiesReset: true,
  systemTags: ["status", "name", "method", "error_code", "expected_response"],
  scenarios: {
    benchmark: mode === "measure"
      ? { executor: "constant-vus", vus: 20, duration: `${durationSeconds}s`, gracefulStop: "10s" }
      : { executor: "per-vu-iterations", vus: 20, iterations: mode === "smoke" ? 10 : 1, maxDuration: "45s" },
  },
  thresholds: mode === "access" ? { t09_access: ["rate==1"], t09_auth: ["rate==1"] } : { t09_auth: ["rate==1"] },
};

const date = (value) => value === null ? null : new Date(value).toISOString();
const uuid = (value) => typeof value === "string" && /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value);
const terminal = (row) => row.terminalLate !== null;
const late = (row, asOf) => !terminal(row) && Date.parse(row.currentDue ?? row.requested) < asOf;

let actor, readRows, stableRows, writeRows, outside, projects, services, csrf;
let sequence = 0;
let readIndex = 0;
let writeIndex = 0;
let randomState;

function random() {
  randomState = (Math.imul(1664525, randomState) + 1013904223) >>> 0;
  return randomState / 4294967296;
}

function key() {
  const bytes = new Uint8Array(randomBytes(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, "0")).join("");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

function body(response) {
  try { return response.json(); } catch (_) { return null; }
}

function request(path, name, input, headers = {}) {
  const params = { tags: { name }, timeout: "5s", redirects: 0 };
  if (input === undefined) return http.get(base + path, params);
  params.headers = { "Content-Type": "application/json", "X-CSRF-Token": csrf, ...headers };
  return http.post(base + path, JSON.stringify(input), params);
}

function login() {
  ({ actor, readRows, stableRows, writeRows, outside } = fixture[exec.vu.idInTest - 1]);
  randomState = 90125 + actor.vu;
  projects = [...new Set(readRows.map((row) => row.project))];
  services = [...new Set(readRows.map((row) => row.service))];
  const jar = http.cookieJar();
  const anonymous = request("/api/auth/csrf", "auth.csrf");
  csrf = body(anonymous)?.token;
  const initialSession = jar.cookiesForURL(base + "/api/me").JSESSIONID?.[0];
  const authenticated = request("/api/auth/login", "auth.login", {
    username: actor.username, password: "Demo-T02-2026!",
  });
  const identity = body(authenticated);
  const session = jar.cookiesForURL(base + "/api/me").JSESSIONID?.[0];
  const token = request("/api/auth/csrf", "auth.csrf");
  csrf = body(token)?.token;
  const ok = anonymous.status === 200 && authenticated.status === 200 && token.status === 200 &&
    typeof csrf === "string" && identity?.id === actor.id && identity.role === actor.role &&
    Boolean(initialSession && session && session !== initialSession);
  auth.add(ok, { vu: String(actor.vu), role: actor.role,
    elapsed: String(mode === "measure" ? Math.floor(elapsedMs()) : 0) });
  if (!ok) {
    exec.test.fail(`login failed for VU ${actor.vu}: ${authenticated.status}`);
    csrf = null;
  }
}

function rowMatches(row, expected, status = expected.status) {
  return row.id === expected.id && row.service?.code === expected.service &&
    row.project?.id === expected.project && row.createdAt === date(expected.creator) &&
    row.effectiveDueAt === date(expected.currentDue ?? expected.requested) &&
    row.dueKind === (expected.currentDue ? "PROMISED" : "REQUESTED") &&
    row.terminalLate === expected.terminalLate && (!status || row.status === status) &&
    Array.isArray(row.attention) && typeof row.responsible === "string";
}

function detailMatches(detail, row, status = row.status, version = row.version) {
  return detail && rowMatches(detail, row, status) && detail.version === version &&
    detail.requestedDueAt === date(row.requested) &&
    detail.initialPromisedDueAt === date(row.firstDue) && detail.currentDueAt === date(row.currentDue) &&
    detail.contacts?.author?.email?.endsWith("@demo.invalid") &&
    detail.contacts?.service?.email?.endsWith("@demo.invalid") &&
    (actor.role === "REQUESTER" ? detail.durations === null : detail.durations?.calendarMs >= 0) &&
    Array.isArray(detail.availableActions);
}

function pageMatches(result, expected, page, size, matches) {
  const items = expected.slice(page * size, (page + 1) * size);
  return result?.page === page && result.size === size && result.total === expected.length &&
    Array.isArray(result.items) && result.items.length === items.length &&
    result.items.every((item, index) => matches(item, items[index]));
}

function listOrOverview(overview, slot) {
  const index = Math.floor(sequence / 10) + actor.vu + slot;
  const service = index % 4 === 1 ? services[Math.floor(index / 4) % services.length] : undefined;
  const project = index % 4 === 2 ? projects[Math.floor(index / 4) % projects.length] : undefined;
  const mode = ["OPEN", "LATE_COMPLETED", "COMPLETED"][index % 3];
  const dueFilter = overview && mode === "OPEN" && index % 2 === 0;
  const statusFilter = overview && mode !== "OPEN" && index % 5 === 0 ? "ACCEPTED" : undefined;
  const page = index % 4 === 0 ? 1 : 0;
  const size = 20;
  const query = [`page=${page}`, `size=${size}`];
  if (service) query.push(`serviceCode=${service}`);
  if (project) query.push(`projectId=${project}`);
  if (overview) query.push(`view=${mode}`);
  if (dueFilter) query.push("openLate=true");
  if (statusFilter) query.push(`status=${statusFilter}`);
  const endpoint = overview ? `overview.${mode}` : "list";
  const path = overview ? "/api/reports/overview" : "/api/requests";
  return {
    endpoint,
    send: () => request(`${path}?${query.join("&")}`, endpoint),
    valid: (result) => {
      const scoped = readRows.filter((row) => (!service || row.service === service) && (!project || row.project === project));
      const match = (item, row) => rowMatches(item, row, row.writer ? null : row.status) &&
        !("contacts" in item) && !("description" in item) && !("version" in item);
      if (!overview) return pageMatches(result, scoped, page, size, match);
      const asOf = Date.parse(result?.asOf);
      const open = scoped.filter((row) => !terminal(row));
      const openLate = open.filter((row) => late(row, asOf));
      const expected = mode === "OPEN" ? (dueFilter ? openLate : open) :
        scoped.filter((row) => terminal(row) &&
          (mode !== "LATE_COMPLETED" || row.terminalLate) && (!statusFilter || row.status === statusFilter));
      return Number.isFinite(asOf) && result.openTotals?.all === open.length &&
        result.openTotals.late === openLate.length && Array.isArray(result.cohorts) &&
        result.cohorts.reduce((sum, cohort) => sum + cohort.total, 0) === scoped.length &&
        result.cohorts.reduce((sum, cohort) => sum + cohort.open, 0) === open.length &&
        pageMatches(result.rows, expected, page, size, match);
    },
  };
}

function detailOrHistory(history, row) {
  const endpoint = history ? "history" : "detail";
  return {
    endpoint,
    send: () => request(`/api/requests/${row.id}${history ? "/history" : ""}`, endpoint),
    valid: (result) => history
      ? pageMatches(result, row.events.filter((event) => actor.role !== "REQUESTER" || event[2] === "PUBLIC"),
          0, 20, (item, event) => item.id === event[0] && item.type === event[1] &&
            typeof item.actorName === "string" && item.details && !("correlationId" in item) &&
            (item.type !== "COMMENT_ADDED" || (item.details.visibility === event[2] &&
              item.details.text?.startsWith(`t09-${event[2].toLowerCase()}-seed-`))))
      : detailMatches(result, row),
  };
}

const finalStatus = { assign: "IN_PROGRESS", answer: "IN_PROGRESS",
  ask: "WAITING_CLARIFICATION", submit_result: "WAITING_ACCEPTANCE" };

function write(row) {
  if (!row) throw new Error(`VU ${actor.vu} exhausted its write targets`);
  const action = row.action;
  const idempotencyKey = key();
  const text = `Synthetic benchmark action ${actor.vu}/${row.slot}`;
  const visibility = actor.role === "REQUESTER" ? "PUBLIC" : "INTERNAL";
  const path = `/api/requests/${row.id}`;
  const input = action === "comment" ? { text, visibility } : { expectedVersion: row.version };
  if (action === "assign") input.assigneeId = row.targetAssignee;
  if (action !== "comment" && action !== "assign") input.text = text;
  return {
    endpoint: action, expectedStatus: action === "comment" ? 201 : 200,
    tags: { key: idempotencyKey, target: row.id },
    send: () => request(action === "comment" ? path + "/comments" : path + "/actions/" + action,
      action, input, { "Idempotency-Key": idempotencyKey }),
    valid: (result) => result?.requestId === row.id && uuid(result.eventId) &&
      result.replayed === false &&
      (["assign", "answer"].includes(action) ? result.entityId === null : uuid(result.entityId)) &&
      detailMatches(result.request, row, finalStatus[action] ?? row.status,
        row.version + (action === "comment" ? 0 : 1)) &&
      (action !== "assign" || result.request.contacts.assignee?.email?.startsWith("executor.")) &&
      (action !== "submit_result" || result.request.result?.text === text),
  };
}

function runOperation(operation, call) {
  const elapsed = mode === "measure" ? elapsedMs() : 0;
  const response = call.send();
  const duration = mode === "measure" ? elapsedMs() - elapsed : response.timings.duration;
  const result = body(response);
  const status = response.status;
  const outcome = status === (call.expectedStatus ?? 200) && call.valid(result) ? "ok" :
    status >= 200 && status < 300 ? "bad_content" : "unexpected";
  const phase = mode === "smoke" ? mode : elapsed < phases.warmup * 1000 ? "warmup" :
    elapsed < (phases.warmup + phases.steady) * 1000 ? "steady" : "cooldown";
  attempts.add(duration, { phase, operation, endpoint: call.endpoint, outcome,
    clock: mode === "measure" ? "constant-vus-progress" : "http-timings",
    status: String(status), vu: String(actor.vu), second: String(Math.floor(elapsed / 1000)),
    ...call.tags, ...(outcome === "unexpected" ? { code: result?.code ?? "" } : {}),
    ...(call.tags && outcome === "ok" ? { event: result.eventId, entity: result.entityId ?? "" } : {}) });
  if (outcome !== "ok") {
    console.error(`VU ${actor.vu} ${call.endpoint}: ${status} ${outcome} ${result?.code ?? ""}`);
  }
}

function accessControls() {
  const own = stableRows.find((row) => row.status === "IN_PROGRESS");
  const verify = (ok, name) => controls.add(Boolean(ok), { vu: String(actor.vu), name });
  const history = detailOrHistory(true, own);
  const response = history.send();
  verify(response.status === 200 && history.valid(body(response)), "visible history projection");
  if (outside) {
    for (const suffix of ["", "/history"]) {
      const denied = request(`/api/requests/${outside}${suffix}`, "acl.denied");
      verify(denied.status === 404 && body(denied)?.code === "NOT_FOUND", `private target${suffix}`);
    }
    const forbidden = request("/api/reports/overview", "acl.overview");
    verify(forbidden.status === 403 && body(forbidden)?.code === "FORBIDDEN", "restricted overview");
  }
  if (actor.role === "REQUESTER" || actor.role === "ORG_MANAGER") {
    const forbidden = request(`/api/requests/${own.id}/comments`, "acl.comment",
      { text: "Synthetic rejected comment", visibility: "INTERNAL" }, { "Idempotency-Key": key() });
    verify(forbidden.status === 403 && body(forbidden)?.code === "FORBIDDEN", "restricted comment");
  }
  if (actor.role === "EXECUTOR") {
    const stale = request(`/api/requests/${own.id}/actions/ask`, "acl.stale",
      { text: "Synthetic stale clarification", expectedVersion: own.version + 1 }, { "Idempotency-Key": key() });
    verify(stale.status === 409 && body(stale)?.code === "STALE_VERSION", "deliberate stale version");
  }
}

export default function () {
  if (!actor) login();
  if (!csrf) { sleep(1); return; }
  if (mode === "access") { accessControls(); return; }
  if (mode === "measure" && elapsedMs() >= 1000 * durationSeconds) return;
  const slot = (sequence + actor.vu) % 10;
  sequence++;
  if (slot % 2 === 0) {
    runOperation("list", listOrOverview(false, slot));
  } else if (actor.role === "ORG_MANAGER") {
    runOperation("overview", listOrOverview(true, slot));
  } else if (slot === 9 || (actor.vu <= 4 && slot === 5)) {
    runOperation("write", write(writeRows[writeIndex++]));
  } else {
    const row = stableRows[(actor.vu * 73 + readIndex++ * 19) % stableRows.length];
    runOperation("detail", detailOrHistory(mode === "smoke" && slot === 3, row));
  }
  if (mode === "measure") sleep(0.5 + 1.5 * random());
}
