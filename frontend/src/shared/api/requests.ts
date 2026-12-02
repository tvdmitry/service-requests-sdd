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
export type CommentVisibility = "PUBLIC" | "INTERNAL";
export type RequestCommand =
  | {
      action: "ask" | "answer" | "submit_result";
      input: { expectedVersion: number; text: string };
    }
  | { action: "accept"; input: { expectedVersion: number; resultId: string } }
  | {
      action: "return";
      input: { expectedVersion: number; resultId: string; reason: string };
    }
  | { action: "refuse"; input: { expectedVersion: number; reason: string } }
  | { action: "confirm_requested_due"; input: { expectedVersion: number } }
  | {
      action: "propose_due";
      input: { expectedVersion: number; proposedDueAt: string; reason: string };
    }
  | {
      action: "approve_due" | "reject_due";
      input: { expectedVersion: number; proposalId: string };
    }
  | {
      action: "comment";
      input: { text: string; visibility: CommentVisibility };
    };
export type RequestAction = RequestCommand["action"];
type ProposalStatus =
  | "PENDING"
  | "APPROVED"
  | "REJECTED"
  | "EXPIRED"
  | "SUPERSEDED";
type ProposalClosure = {
  closedProposalId?: string;
  closedProposalStatus?: "EXPIRED" | "SUPERSEDED";
  closedProposalAt?: string;
};
type DueChange = {
  previousDueAt: string;
  newDueAt: string;
  previousDueKind: Row["dueKind"];
};
type DueOffer = {
  proposalId: string;
  previousDueAt: string;
  proposedDueAt: string;
  reason: string;
};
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
  | {
      type: "CLARIFICATION_ASKED" | "CLARIFICATION_ANSWERED";
      details: { intervalId: string; text: string };
    }
  | {
      type: "RESULT_SUBMITTED";
      details: {
        resultId: string;
        revisionNumber: number;
        text: string;
      } & ProposalClosure;
    }
  | { type: "RETURNED"; details: { resultId: string; reason: string } }
  | {
      type: "ACCEPTED";
      details: {
        resultId: string;
        effectiveDueAt: string;
        dueKind: Row["dueKind"];
        terminalLate: boolean;
      };
    }
  | {
      type: "REFUSED";
      details: {
        reason: string;
        intervalId?: string;
        effectiveDueAt: string;
        dueKind: Row["dueKind"];
        terminalLate: boolean;
      } & ProposalClosure;
    }
  | { type: "DUE_CONFIRMED"; details: DueChange & ProposalClosure }
  | { type: "DUE_PROPOSED"; details: DueOffer & ProposalClosure }
  | { type: "DUE_REJECTED"; details: DueOffer & { proposedByName: string } }
  | {
      type: "DUE_APPROVED";
      details: DueChange & {
        proposalId: string;
        reason: string;
        proposedByName: string;
        overdueFrom?: string;
        overdueUntil?: string;
      };
    }
  | {
      type: "COMMENT_ADDED";
      details: {
        commentId: string;
        text: string;
        visibility: CommentVisibility;
      };
    }
);

export type Row = {
  id: string;
  project: { id: string; name: string };
  service: { code: ServiceCode; name: string };
  status:
    | "NEW"
    | "IN_PROGRESS"
    | "WAITING_CLARIFICATION"
    | "WAITING_ACCEPTANCE"
    | "ACCEPTED"
    | "REFUSED";
  responsible: string;
  createdAt: string;
  effectiveDueAt: string;
  dueKind: "REQUESTED" | "PROMISED";
  openLate: boolean;
  terminalLate: boolean | null;
  acceptanceOver24h: boolean;
  nextAction: {
    code:
      | "ASSIGN"
      | "PERFORM_WORK"
      | "REWORK_RESULT"
      | "ANSWER_CLARIFICATION"
      | "REVIEW_RESULT";
    role: Role;
  } | null;
  blockedReason:
    | "UNASSIGNED"
    | "CLARIFICATION_REQUIRED"
    | "ACCEPTANCE_REQUIRED"
    | null;
  attention: {
    code:
      | "ASSIGN"
      | "REWORK_RESULT"
      | "ANSWER_CLARIFICATION"
      | "REVIEW_RESULT"
      | "ACCEPTANCE_OVER_24H"
      | "REVIEW_DUE_PROPOSAL"
      | "PROPOSAL_EXPIRED"
      | "OPEN_LATE";
    since: string;
  }[];
};

type Contact = { displayName: string; email: string };
type DetailFields = {
  asOf: string;
  description: string;
  version: number;
  requestedDueAt: string;
  initialPromisedDueAt: string | null;
  currentDueAt: string | null;
  result: { id: string; text: string; submittedAt: string } | null;
  proposal: {
    id: string;
    status: ProposalStatus;
    proposedDueAt: string;
    reason: string;
    proposedAt: string;
  } | null;
  terminalAt: string | null;
  refusalReason: string | null;
  contacts: { author: Contact; assignee: Contact | null; service: Contact };
  durations: {
    calendarMs: number;
    clarificationMs: number;
    calendarWithoutClarificationMs: number;
  } | null;
  availableActions: (AssignmentAction | RequestAction)[];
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
  entityId: string | null;
  replayed: boolean;
  request: Detail;
};
export type Page<T> = { items: T[]; page: number; size: number; total: number };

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

async function postAction(
  id: string,
  action: AssignmentAction | RequestAction,
  key: string,
  input: AssignmentInput | RequestCommand["input"],
  accountId: string,
  signal: AbortSignal,
) {
  const endpoint = action === "comment" ? "comments" : `actions/${action}`;
  const result = await postWithCsrf<Mutation>(
    `/api/requests/${encodeURIComponent(id)}/${endpoint}`,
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
    typeof result.replayed !== "boolean" ||
    ((action === "comment" || action === "propose_due") &&
      (typeof result.entityId !== "string" || !isUuid(result.entityId)))
  ) {
    throw new Error("Сервер вернул нечитаемый результат отправки.");
  }
  return result;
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
  assign: (
    id: string,
    action: AssignmentAction,
    key: string,
    input: AssignmentInput,
    accountId: string,
    signal: AbortSignal,
  ) => postAction(id, action, key, input, accountId, signal),
  command: (
    id: string,
    command: RequestCommand,
    key: string,
    accountId: string,
    signal: AbortSignal,
  ) => postAction(id, command.action, key, command.input, accountId, signal),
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
