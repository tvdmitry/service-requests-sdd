import { useCallback, useState } from "react";
import { Link, useParams } from "react-router";
import { errorMessage } from "../../shared/api/http";
import {
  isUuid,
  requestsApi,
  type Detail,
  type RequestEvent,
  type Row,
} from "../../shared/api/requests";
import { roleNames, type Role } from "../../shared/api/session";
import { AssignmentForm } from "./AssignmentForm";
import { TransitionForms } from "./TransitionForms";
import { issueTypes } from "./requestForm";
import { useRequestResource, useRequestSession } from "./useRequestResource";

const dateFormat = new Intl.DateTimeFormat("ru-RU", {
  dateStyle: "medium",
  timeStyle: "short",
});
export const statuses = {
  NEW: "Новая",
  IN_PROGRESS: "В работе",
  WAITING_CLARIFICATION: "На уточнении",
  WAITING_ACCEPTANCE: "На приёмке",
  ACCEPTED: "Принята",
  REFUSED: "Отказано",
};
const actions = {
  ASSIGN: "Назначить исполнителя",
  PERFORM_WORK: "Выполнить заявку",
  REWORK_RESULT: "Доработать результат",
  ANSWER_CLARIFICATION: "Ответить на уточнение",
  REVIEW_RESULT: "Проверить и принять или вернуть результат",
};
const reasons = {
  UNASSIGNED: "Без назначения",
  CLARIFICATION_REQUIRED: "Ожидается уточнение",
  ACCEPTANCE_REQUIRED: "Ожидается приёмка",
};
const dueKinds = {
  REQUESTED: "Запрошенный срок",
  PROMISED: "Согласованный срок",
};

export function requestListTitle(role: Role) {
  if (role === "REQUESTER") return "Мои заявки";
  if (role === "EXECUTOR") return "Назначенные мне";
  return role === "SERVICE_MANAGER" ? "Очередь службы" : "Заявки";
}

export function date(utc: string) {
  return <time dateTime={utc}>{dateFormat.format(new Date(utc))}</time>;
}

export function RequestListPage() {
  const { account } = useRequestSession();
  const [page, setPage] = useState(0);
  const load = useCallback(
    (signal: AbortSignal) => requestsApi.list(page, signal),
    [page],
  );
  const { result, reload } = useRequestResource(load);

  return (
    <section className="request-page">
      <h2>{requestListTitle(account.role)}</h2>
      {!result ? (
        <p>Загружаем заявки…</p>
      ) : "error" in result ? (
        <p role="alert">{errorMessage(result.error)}</p>
      ) : (
        <>
          {result.data.items.length === 0 && (
            <p>На этой странице нет заявок.</p>
          )}
          {result.data.items.length > 0 && (
            <ul className="request-list">
              {result.data.items.map((row) => (
                <RequestListRow key={row.id} row={row} />
              ))}
            </ul>
          )}
          {(page > 0 || result.data.total > result.data.size) && (
            <nav className="request-nav" aria-label="Страницы заявок">
              <button
                type="button"
                disabled={page === 0}
                onClick={() => setPage(page - 1)}
              >
                Назад
              </button>
              <span>Страница {page + 1}</span>
              <button
                type="button"
                disabled={(page + 1) * result.data.size >= result.data.total}
                onClick={() => setPage(page + 1)}
              >
                Далее
              </button>
            </nav>
          )}
        </>
      )}
      <button type="button" disabled={!result} onClick={reload}>
        Обновить список
      </button>
    </section>
  );
}

export function RequestListRow({
  row,
  filterByProject,
}: {
  row: Row;
  filterByProject?: (projectId: string) => void;
}) {
  return (
    <li>
      <Link to={`/requests/${row.id}`}>{row.service.name}</Link>
      <span>
        {row.project.name} · {date(row.createdAt)}
      </span>
      <span>Ответственный: {row.responsible}</span>
      <span>
        {statuses[row.status]} · {dueKinds[row.dueKind]}{" "}
        {date(row.effectiveDueAt)}
        {hasExpiredProposal(row) && " · Предложение истекло"}
      </span>
      {row.nextAction && (
        <span>
          {row.blockedReason && `${reasons[row.blockedReason]} · `}
          {actions[row.nextAction.code]} · {roleNames[row.nextAction.role]}
        </span>
      )}
      {row.terminalLate && (
        <span>
          {row.status === "REFUSED" ? "Отказано" : "Принята"} с опозданием
        </span>
      )}
      {filterByProject && row.terminalLate === false && (
        <span>Завершена в срок</span>
      )}
      <RequestAttention row={row} />
      {filterByProject && (
        <button
          type="button"
          className="overview-project-button"
          onClick={() => filterByProject(row.project.id)}
        >
          Только проект «{row.project.name}»
        </button>
      )}
    </li>
  );
}

export function RequestDetailPage() {
  const { id } = useParams();
  if (!id || !isUuid(id)) return <p role="alert">Заявка не найдена.</p>;
  const requestId = id.toLowerCase();
  return <Card key={requestId} id={requestId} />;
}

function Card({ id }: { id: string }) {
  const { account } = useRequestSession();
  const [conflict, setConflict] = useState("");
  const load = useCallback(
    (signal: AbortSignal) => requestsApi.detail(id, signal),
    [id],
  );
  const { result, reload } = useRequestResource(load);
  function refresh(message = "") {
    setConflict(message);
    reload();
  }
  return (
    <section className="request-page">
      <h2>Карточка заявки</h2>
      {account.role === "ORG_MANAGER" && <p>Режим чтения</p>}
      {conflict && <p role="alert">{conflict}</p>}
      {!result ? (
        <p>Загружаем карточку…</p>
      ) : "error" in result ? (
        <p role="alert">{errorMessage(result.error)}</p>
      ) : (
        <>
          <RequestDetails detail={result.data} />
          {result.data.availableActions.map((action) =>
            action === "assign" || action === "reassign" ? (
              <AssignmentForm
                key={action}
                action={action}
                id={id}
                version={result.data.version}
                onRefresh={refresh}
              />
            ) : null,
          )}
        </>
      )}
      <TransitionForms
        key={account.id}
        id={id}
        detail={result && "data" in result ? result.data : null}
        onRefresh={refresh}
      />
      {result && "data" in result && <RequestHistory id={id} />}
      <button type="button" disabled={!result} onClick={() => refresh()}>
        Обновить карточку
      </button>
    </section>
  );
}

function RequestAttention({ row }: { row: Row }) {
  const labels = {
    ASSIGN: "Требует назначения",
    REWORK_RESULT: "Результат возвращён на доработку",
    ANSWER_CLARIFICATION: "Требуется ответ на вопрос",
    REVIEW_RESULT: "Результат ожидает вашего решения",
    ACCEPTANCE_OVER_24H: "Ожидание приёмки от 24 часов",
    REVIEW_DUE_PROPOSAL: "Требуется решение по предложенному сроку",
    OPEN_LATE: "Просрочена",
  };
  const signals = row.attention.flatMap(({ code }) =>
    code === "PROPOSAL_EXPIRED" ? [] : [{ code, label: labels[code] }],
  );
  return (
    <>
      {row.acceptanceOver24h && <span>Требует внимания</span>}
      {signals.length > 0 && (
        <ul className="request-attention" aria-label="Сигналы внимания">
          {signals.map((item) => (
            <li key={item.code}>{item.label}</li>
          ))}
        </ul>
      )}
    </>
  );
}

function hasExpiredProposal(row: Row) {
  return row.attention.some((item) => item.code === "PROPOSAL_EXPIRED");
}

function RequestDetails({ detail }: { detail: Detail }) {
  const { details } = detail;
  return (
    <>
      <dl className="request-facts">
        <dt>Проект</dt>
        <dd>{detail.project.name}</dd>
        <dt>Услуга</dt>
        <dd>{detail.service.name}</dd>
        <dt>Состояние</dt>
        <dd>{statuses[detail.status]}</dd>
        <dt>Ответственный</dt>
        <dd>{detail.responsible}</dd>
        {detail.blockedReason && (
          <>
            <dt>Причина ожидания</dt>
            <dd>{reasons[detail.blockedReason]}</dd>
          </>
        )}
        {detail.nextAction && (
          <>
            <dt>Следующий шаг</dt>
            <dd>
              <span>{actions[detail.nextAction.code]}</span>
              <br />
              {roleNames[detail.nextAction.role]}
            </dd>
          </>
        )}
        <dt>Создана</dt>
        <dd>{date(detail.createdAt)}</dd>
        <dt>{dueKinds[detail.dueKind]}</dt>
        <dd>
          {date(detail.effectiveDueAt)}
          {hasExpiredProposal(detail) && " · Предложение истекло"}
        </dd>
        {detail.initialPromisedDueAt && (
          <>
            <dt>Запрошенный срок</dt>
            <dd>{date(detail.requestedDueAt)}</dd>
            <dt>Первый подтверждённый срок</dt>
            <dd>{date(detail.initialPromisedDueAt)}</dd>
          </>
        )}
        {detail.terminalAt && (
          <>
            <dt>
              {detail.status === "REFUSED" ? "Время отказа" : "Время приёмки"}
            </dt>
            <dd>
              {date(detail.terminalAt)}
              {detail.terminalLate && " · с опозданием"}
            </dd>
          </>
        )}
        <dt>Данные на</dt>
        <dd>{date(detail.asOf)}</dd>
      </dl>
      <RequestAttention row={detail} />
      {detail.proposal?.status === "PENDING" && (
        <section aria-labelledby="request-deadline-proposal">
          <h3 id="request-deadline-proposal">Предложение срока</h3>
          <p>Предлагаемая дата {date(detail.proposal.proposedDueAt)}</p>
          <p className="request-description">{detail.proposal.reason}</p>
        </section>
      )}
      {detail.refusalReason && (
        <section aria-labelledby="request-refusal">
          <h3 id="request-refusal">Причина отказа</h3>
          <p className="request-description">{detail.refusalReason}</p>
        </section>
      )}
      {detail.result && (
        <section aria-labelledby="request-result">
          <h3 id="request-result">Результат</h3>
          <p className="request-description">{detail.result.text}</p>
          <p>Передан {date(detail.result.submittedAt)}</p>
        </section>
      )}
      <h3>Описание</h3>
      <p className="request-description">{detail.description}</p>
      <h3>Реквизиты услуги</h3>
      <dl className="request-facts">
        {"issueType" in details ? (
          <>
            <dt>Тип проблемы</dt>
            <dd>{issueTypes[details.issueType]}</dd>
            <dt>Место или система</dt>
            <dd>{details.locationOrSystem}</dd>
            <dt>Влияние</dt>
            <dd>{details.impact}</dd>
          </>
        ) : (
          <>
            <dt>Откуда</dt>
            <dd>{details.pickup}</dd>
            <dt>Куда</dt>
            <dd>{details.destination}</dd>
            <dt>Время поездки</dt>
            <dd>{date(details.tripAt)}</dd>
            <dt>Пассажиры</dt>
            <dd>{details.passengerCount}</dd>
          </>
        )}
      </dl>
      <h3>Контакты</h3>
      <dl className="request-facts">
        <dt>Заявитель</dt>
        <dd>
          {detail.contacts.author.displayName} · {detail.contacts.author.email}
        </dd>
        {detail.contacts.assignee && (
          <>
            <dt>Исполнитель</dt>
            <dd>
              {detail.contacts.assignee.displayName} ·{" "}
              {detail.contacts.assignee.email}
            </dd>
          </>
        )}
        <dt>Служба</dt>
        <dd>
          {detail.contacts.service.displayName} ·{" "}
          {detail.contacts.service.email}
        </dd>
      </dl>
      {detail.durations && (
        <>
          <h3>Длительность</h3>
          <dl className="request-facts">
            <dt>Календарная длительность</dt>
            <dd>{duration(detail.durations.calendarMs)}</dd>
            <dt>Ожидание уточнения</dt>
            <dd>{duration(detail.durations.clarificationMs)}</dd>
            <dt>Календарная длительность без ожидания уточнения</dt>
            <dd>{duration(detail.durations.calendarWithoutClarificationMs)}</dd>
          </dl>
        </>
      )}
    </>
  );
}

function duration(ms: number) {
  return `${Math.floor(ms / 3_600_000)} ч ${Math.floor(ms / 60_000) % 60} мин`;
}

function RequestHistory({ id }: { id: string }) {
  const [page, setPage] = useState(0);
  const load = useCallback(
    (signal: AbortSignal) => requestsApi.history(id, page, signal),
    [id, page],
  );
  const { result, reload } = useRequestResource(load);
  return (
    <section aria-labelledby="request-history">
      <h3 id="request-history">История заявки</h3>
      {!result ? (
        <p role="status">Загружаем историю…</p>
      ) : "error" in result ? (
        <>
          <p role="alert">{errorMessage(result.error)}</p>
          <button type="button" onClick={reload}>
            Обновить историю
          </button>
        </>
      ) : (
        <>
          {result.data.items.length === 0 ? (
            <p>На этой странице нет событий.</p>
          ) : (
            <ol className="request-history">
              {result.data.items.map((event) => (
                <li key={event.id}>
                  <strong>
                    {event.type === "COMMENT_ADDED"
                      ? event.details.visibility === "INTERNAL"
                        ? "Внутренний комментарий"
                        : "Публичный комментарий"
                      : eventNames[event.type]}
                  </strong>
                  <span>
                    {date(event.at)} · {event.actorName}
                  </span>
                  <HistoryDetails event={event} />
                </li>
              ))}
            </ol>
          )}
          {(page > 0 || result.data.total > result.data.size) && (
            <nav className="request-nav" aria-label="Страницы истории">
              <button
                type="button"
                disabled={page === 0}
                onClick={() => setPage(page - 1)}
              >
                Назад
              </button>
              <span>Страница {page + 1}</span>
              <button
                type="button"
                disabled={(page + 1) * result.data.size >= result.data.total}
                onClick={() => setPage(page + 1)}
              >
                Далее
              </button>
            </nav>
          )}
        </>
      )}
    </section>
  );
}

const eventNames = {
  CREATED: "Заявка создана",
  ASSIGNED: "Назначен исполнитель",
  REASSIGNED: "Исполнитель изменён",
  CLARIFICATION_ASKED: "Запрошено уточнение",
  CLARIFICATION_ANSWERED: "Получен ответ на уточнение",
  RESULT_SUBMITTED: "Передан результат",
  RETURNED: "Результат возвращён",
  ACCEPTED: "Результат принят",
  REFUSED: "В заявке отказано",
  DUE_CONFIRMED: "Запрошенный срок подтверждён",
  DUE_PROPOSED: "Предложен новый срок",
  DUE_APPROVED: "Новый срок согласован",
  DUE_REJECTED: "Предложение срока отклонено",
};

function ProposalClosed({
  status,
  at,
}: {
  status?: "EXPIRED" | "SUPERSEDED";
  at?: string;
}) {
  if (!status || !at) return null;
  return (
    <span>
      {status === "EXPIRED" ? "Предложение истекло" : "Предложение закрыто"} ·{" "}
      {date(at)}
    </span>
  );
}

function HistoryDetails({ event }: { event: RequestEvent }) {
  switch (event.type) {
    case "CREATED":
      return null;
    case "ASSIGNED":
    case "REASSIGNED":
      return (
        <>
          {event.details.previousAssigneeName && (
            <span>
              Прежний исполнитель: {event.details.previousAssigneeName}
            </span>
          )}
          <span>Новый исполнитель: {event.details.newAssigneeName}</span>
        </>
      );
    case "CLARIFICATION_ASKED":
    case "CLARIFICATION_ANSWERED":
    case "COMMENT_ADDED":
      return <span className="request-description">{event.details.text}</span>;
    case "RESULT_SUBMITTED":
      return (
        <>
          <span>Ревизия {event.details.revisionNumber}</span>
          <span className="request-description">{event.details.text}</span>
          <ProposalClosed
            status={event.details.closedProposalStatus}
            at={event.details.closedProposalAt}
          />
        </>
      );
    case "RETURNED":
      return (
        <span className="request-description">{event.details.reason}</span>
      );
    case "ACCEPTED":
    case "REFUSED":
      return (
        <>
          {event.type === "REFUSED" && (
            <>
              <span className="request-description">
                {event.details.reason}
              </span>
              <ProposalClosed
                status={event.details.closedProposalStatus}
                at={event.details.closedProposalAt}
              />
            </>
          )}
          <span>
            {event.details.terminalLate ? "С опозданием" : "В срок"} ·{" "}
            {dueKinds[event.details.dueKind]}{" "}
            {date(event.details.effectiveDueAt)}
          </span>
        </>
      );
    case "DUE_CONFIRMED":
      return (
        <>
          <span>{date(event.details.newDueAt)}</span>
          <ProposalClosed
            status={event.details.closedProposalStatus}
            at={event.details.closedProposalAt}
          />
        </>
      );
    case "DUE_PROPOSED":
    case "DUE_REJECTED":
      return (
        <>
          <span>Предложенный срок {date(event.details.proposedDueAt)}</span>
          {event.type === "DUE_REJECTED" && (
            <span>Предложил: {event.details.proposedByName}</span>
          )}
          <span className="request-description">{event.details.reason}</span>
          {event.type === "DUE_PROPOSED" && (
            <ProposalClosed
              status={event.details.closedProposalStatus}
              at={event.details.closedProposalAt}
            />
          )}
        </>
      );
    case "DUE_APPROVED":
      return (
        <>
          <span>
            {dueKinds[event.details.previousDueKind]}{" "}
            {date(event.details.previousDueAt)}
          </span>
          <span>Новый согласованный срок {date(event.details.newDueAt)}</span>
          <span>Предложил: {event.details.proposedByName}</span>
          <span className="request-description">{event.details.reason}</span>
          {event.details.overdueFrom && event.details.overdueUntil && (
            <span>
              Период просрочки с {date(event.details.overdueFrom)} по{" "}
              {date(event.details.overdueUntil)}
            </span>
          )}
        </>
      );
  }
}
