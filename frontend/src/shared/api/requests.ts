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

export type Row = {
  id: string;
  project: { id: string; name: string };
  service: { code: ServiceCode; name: string };
  status: "NEW";
  responsible: string;
  createdAt: string;
  effectiveDueAt: string;
  dueKind: "REQUESTED";
  openLate: boolean;
  terminalLate: null;
  acceptanceOver24h: boolean;
  nextAction: { code: "ASSIGN"; role: Role };
  blockedReason: "UNASSIGNED";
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
  availableActions: string[];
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

export const requestsApi = {
  list: (page: number, signal: AbortSignal) =>
    request<Page<Row>>(`/api/requests?page=${page}`, { signal }),
  detail: (id: string, signal: AbortSignal) =>
    request<Detail>(`/api/requests/${encodeURIComponent(id)}`, { signal }),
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
