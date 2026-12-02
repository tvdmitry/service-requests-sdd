import { postWithCsrf, request } from "./http";
import type { Role } from "./session";

export type IssueType = "HARDWARE" | "SOFTWARE" | "ACCESS";
type CommonForm = {
  projectId: string;
  description: string;
  requestedDueAt: string;
};
type ItForm = {
  serviceCode: "IT_SUPPORT";
  details: { issueType: IssueType; locationOrSystem: string; impact: string };
};
type TransportForm = {
  serviceCode: "TRANSPORT";
  details: {
    pickup: string;
    destination: string;
    tripAt: string;
    passengerCount: number;
  };
};
type ServiceForm = ItForm | TransportForm;
export type RequestInput = CommonForm & ServiceForm;
export type ServiceCode = ServiceForm["serviceCode"];
export type AssignmentAction = "assign" | "reassign";
export type AssignmentInput = { assigneeId: string; expectedVersion: number };
export type RequestEvent = {
  id: string;
  at: string;
  actorName: string;
} & (
  | { type: "CREATED"; details: { status: "NEW" } }
  | {
      type: "ASSIGNED" | "REASSIGNED";
      details: { previousAssigneeName: string | null; newAssigneeName: string };
    }
);

export type Row = {
  id: string;
  project: { id: string; name: string };
  service: { code: ServiceCode; name: string };
  status: "NEW" | "IN_PROGRESS";
  responsible: string;
  createdAt: string;
  effectiveDueAt: string;
  dueKind: "REQUESTED";
  openLate: boolean;
  terminalLate: null;
  acceptanceOver24h: boolean;
  nextAction: { code: "ASSIGN" | "PERFORM_WORK"; role: Role };
  blockedReason: "UNASSIGNED" | null;
  attention: { code: "ASSIGN" | "OPEN_LATE"; since: string }[];
};

type Contact = { displayName: string; email: string };
type DetailFields = {
  asOf: string;
  description: string;
  version: number;
  requestedDueAt: string;
  initialPromisedDueAt: null;
  currentDueAt: null;
  result: null;
  proposal: null;
  terminalAt: null;
  refusalReason: null;
  contacts: { author: Contact; assignee: Contact | null; service: Contact };
  durations: {
    calendarMs: number;
    clarificationMs: number;
    calendarWithoutClarificationMs: number;
  } | null;
  availableActions: AssignmentAction[];
};
export type Detail = DetailFields &
  (Omit<Row, "service"> &
    (
      | {
          service: Row["service"] & { code: "IT_SUPPORT" };
          details: ItForm["details"];
        }
      | {
          service: Row["service"] & { code: "TRANSPORT" };
          details: TransportForm["details"];
        }
    ));
export type Mutation = {
  requestId: string;
  eventId: string;
  entityId: null;
  replayed: boolean;
  request: Detail;
};
type Page<T> = { items: T[]; page: number; size: number; total: number };

export function isUuid(value: string) {
  return /^[a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12}$/i.test(value);
}

export function newIdempotencyKey() {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  const view = new DataView(bytes.buffer);
  view.setUint8(6, (view.getUint8(6) & 0x0f) | 0x40);
  view.setUint8(8, (view.getUint8(8) & 0x3f) | 0x80);
  const hex = Array.from(bytes, (byte) =>
    byte.toString(16).padStart(2, "0"),
  ).join("");
  return [
    hex.slice(0, 8),
    hex.slice(8, 12),
    hex.slice(12, 16),
    hex.slice(16, 20),
    hex.slice(20),
  ].join("-");
}

export const requestsApi = {
  list: (page: number, signal: AbortSignal) =>
    request<Page<Row>>(`/api/requests?page=${page}`, { signal }),
  detail: (id: string, signal: AbortSignal) =>
    request<Detail>(`/api/requests/${encodeURIComponent(id)}`, { signal }),
  history: (id: string, page: number, signal: AbortSignal) =>
    request<Page<RequestEvent>>(
      `/api/requests/${encodeURIComponent(id)}/history?page=${page}`,
      { signal },
    ),
  assign: async (
    id: string,
    action: AssignmentAction,
    key: string,
    input: AssignmentInput,
    accountId: string,
    signal: AbortSignal,
  ) => {
    const result = await postWithCsrf<Mutation>(
      `/api/requests/${encodeURIComponent(id)}/actions/${action}`,
      input,
      {
        headers: { "Idempotency-Key": key, "X-Expected-Account": accountId },
        signal,
      },
    );
    if (
      result?.requestId !== id ||
      typeof result.eventId !== "string" ||
      !isUuid(result.eventId) ||
      typeof result.replayed !== "boolean"
    ) {
      throw new Error("Сервер вернул нечитаемый результат отправки.");
    }
  },
  create: async (
    key: string,
    input: RequestInput,
    accountId: string,
    signal: AbortSignal,
  ) => {
    const result = await postWithCsrf<Mutation>("/api/requests", input, {
      headers: { "Idempotency-Key": key, "X-Expected-Account": accountId },
      signal,
    });
    if (
      !result ||
      typeof result.requestId !== "string" ||
      !isUuid(result.requestId)
    ) {
      throw new Error("Сервер вернул нечитаемый результат отправки.");
    }
    return result;
  },
};
