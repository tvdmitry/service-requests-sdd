import { useCallback, useState, type FormEvent } from "react";
import { useSearchParams } from "react-router";
import { ApiError, errorMessage } from "../../shared/api/http";
import { loadOverview, type Cohort } from "../../shared/api/reports";
import { isUuid, type Row } from "../../shared/api/requests";
import { date, RequestListRow, statuses } from "../requests/RequestPages";
import {
  useRequestResource,
  useRequestSession,
} from "../requests/useRequestResource";

const openStatuses = [
  "NEW",
  "IN_PROGRESS",
  "WAITING_CLARIFICATION",
  "WAITING_ACCEPTANCE",
] as const;
const terminalStatuses = ["ACCEPTED", "REFUSED"] as const;
const hours = new Intl.NumberFormat("ru-RU", {
  minimumFractionDigits: 1,
  maximumFractionDigits: 1,
});
const percent = new Intl.NumberFormat("ru-RU", {
  style: "percent",
  maximumFractionDigits: 1,
});

export function OverviewPage() {
  const { account } = useRequestSession();
  return (
    <section className="request-page">
      <h2>Сводка</h2>
      {account.role === "ORG_MANAGER" ? (
        <OverviewReport />
      ) : (
        <p role="alert">Доступ запрещён.</p>
      )}
    </section>
  );
}

function OverviewReport() {
  const [params, setParams] = useSearchParams();
  const view = params.get("view") ?? "OPEN";
  const isOpen = view === "OPEN";
  const projectId = params.get("projectId") ?? "";
  const query = params.toString();
  const load = useCallback(
    (signal: AbortSignal) => loadOverview(query, signal),
    [query],
  );
  const { result, reload } = useRequestResource(load);
  const data = result && "data" in result ? result.data : undefined;
  const error = result && "error" in result ? result.error : null;
  const fieldErrors = error instanceof ApiError ? error.fieldErrors : {};
  const projects = [
    ...new Map(
      data?.rows.items.map(({ project }) => [project.id, project]),
    ).values(),
  ];

  function update(name: string, value: string) {
    const selected = new URLSearchParams(params);
    if (name !== "page") selected.delete("page");
    if (name === "view") {
      selected.delete("openLate");
      selected.delete("status");
    }
    if (value) selected.set(name, value);
    else selected.delete(name);
    setParams(selected);
  }

  return (
    <>
      <div className="overview-filters">
        <label className="request-field">
          Режим сводки
          <select
            value={view}
            onChange={(event) => update("view", event.target.value)}
          >
            <option value="OPEN">Открытые</option>
            <option value="LATE_COMPLETED">Завершены с опозданием</option>
            <option value="COMPLETED">Все завершённые</option>
          </select>
        </label>
        <label className="request-field">
          Услуга
          <select
            value={params.get("serviceCode") ?? ""}
            onChange={(event) => update("serviceCode", event.target.value)}
          >
            <option value="">Все услуги</option>
            <option value="IT_SUPPORT">ИТ-поддержка</option>
            <option value="TRANSPORT">Транспорт</option>
          </select>
        </label>
        <label className="request-field">
          {isOpen ? "Состояние" : "Исход"}
          <select
            value={params.get("status") ?? ""}
            onChange={(event) => update("status", event.target.value)}
          >
            <option value="">{isOpen ? "Все состояния" : "Все исходы"}</option>
            {(isOpen ? openStatuses : terminalStatuses).map((status) => (
              <option value={status} key={status}>
                {statuses[status]}
              </option>
            ))}
          </select>
        </label>
        {isOpen && (
          <label className="request-field">
            Просрочка
            <select
              value={params.get("openLate") ?? ""}
              onChange={(event) => update("openLate", event.target.value)}
            >
              <option value="">Все открытые</option>
              <option value="true">Только просроченные</option>
              <option value="false">Без просрочки</option>
            </select>
          </label>
        )}
        <ProjectFilter
          key={projectId}
          projectId={projectId}
          projects={projects}
          serverError={fieldErrors.projectId}
          onApply={(id) => update("projectId", id)}
        />
      </div>
      {error !== null && <p role="alert">{errorMessage(error)}</p>}
      {error instanceof ApiError &&
        (error.status === 400 || error.status === 422) && (
          <button type="button" onClick={() => setParams({})}>
            Сбросить фильтры
          </button>
        )}
      {!result && <p role="status">Загружаем сводку…</p>}
      <button type="button" disabled={!result} onClick={reload}>
        Обновить сводку
      </button>
      {data && (
        <>
          <dl className="request-facts">
            <dt>Время среза</dt>
            <dd>{date(data.asOf)}</dd>
            <dt>Открытые</dt>
            <dd>{data.openTotals.all}</dd>
            <dt>Просроченные открытые</dt>
            <dd>{data.openTotals.late}</dd>
            <dt>Заявки по фильтрам</dt>
            <dd>{data.rows.total}</dd>
          </dl>
          {data.rows.items.length === 0 && (
            <p>
              {data.rows.total
                ? "На этой странице нет заявок."
                : "По выбранным фильтрам заявок нет."}
            </p>
          )}
          {data.rows.items.length > 0 && (
            <ul className="request-list" aria-label="Заявки сводки">
              {data.rows.items.map((row) => (
                <RequestListRow
                  key={row.id}
                  row={row}
                  filterByProject={(id) => update("projectId", id)}
                />
              ))}
            </ul>
          )}
          {(data.rows.page > 0 || data.rows.total > data.rows.size) && (
            <nav className="request-nav" aria-label="Страницы сводки">
              <button
                type="button"
                disabled={data.rows.page === 0}
                onClick={() => update("page", String(data.rows.page - 1))}
              >
                Назад
              </button>
              <span>Страница {data.rows.page + 1}</span>
              <button
                type="button"
                disabled={
                  (data.rows.page + 1) * data.rows.size >= data.rows.total
                }
                onClick={() => update("page", String(data.rows.page + 1))}
              >
                Далее
              </button>
            </nav>
          )}
          <section aria-labelledby="cohorts-heading">
            <h3 id="cohorts-heading">Когорты по месяцу создания (UTC)</h3>
            {data.cohorts.length === 0 && <p>Нет данных</p>}
            {data.cohorts.map((cohort) => (
              <CohortMetrics key={cohort.month} cohort={cohort} />
            ))}
          </section>
        </>
      )}
    </>
  );
}

function ProjectFilter({
  projectId,
  projects,
  serverError,
  onApply,
}: {
  projectId: string;
  projects: Row["project"][];
  serverError: string | undefined;
  onApply: (projectId: string) => void;
}) {
  const [error, setError] = useState("");
  const message = error || serverError;

  function apply(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const input = event.currentTarget.elements.namedItem("projectId");
    if (!(input instanceof HTMLInputElement)) return;
    const value = input.value.trim();
    if (value && !isUuid(value)) {
      setError("Выберите проект из списка или введите его ID.");
      input.focus();
      return;
    }
    setError("");
    onApply(value);
  }

  return (
    <form className="overview-project" onSubmit={apply}>
      <label className="request-field">
        Проект
        <input
          name="projectId"
          list="overview-projects"
          defaultValue={projectId}
          placeholder="Все проекты"
          aria-describedby={
            message ? "overview-project-error" : "overview-project-hint"
          }
          aria-invalid={Boolean(message)}
          onChange={() => setError("")}
        />
      </label>
      <datalist id="overview-projects">
        {projects.map((project) => (
          <option key={project.id} value={project.id}>
            {project.name}
          </option>
        ))}
      </datalist>
      {message && (
        <span className="field-error" id="overview-project-error" role="alert">
          {message}
        </span>
      )}
      <span id="overview-project-hint">
        Выберите проект из заявок на странице или укажите его ID.
      </span>
      <button type="submit">Применить фильтры</button>
    </form>
  );
}

function fraction(numerator: number, denominator: number) {
  return denominator
    ? `${numerator} из ${denominator} · ${percent.format(numerator / denominator)}`
    : "Нет данных";
}

function median(value: number | null) {
  return value === null ? "Нет данных" : `${hours.format(value)} ч`;
}

function CohortMetrics({ cohort }: { cohort: Cohort }) {
  return (
    <section>
      <h4>{cohort.month}</h4>
      {cohort.open > 0 && <p>Когорта не завершена</p>}
      <dl className="request-facts">
        <dt>Всего заявок</dt>
        <dd>{cohort.total}</dd>
        <dt>Незавершённые</dt>
        <dd>{fraction(cohort.open, cohort.total)}</dd>
        <dt>С подтверждённым сроком</dt>
        <dd>{fraction(cohort.promised, cohort.total)}</dd>
        <dt>Вовремя принятые по согласованному сроку</dt>
        <dd>
          {fraction(
            cohort.onTimeAcceptedWithPromise,
            cohort.acceptedWithPromise,
          )}
        </dd>
        <dt>Позже первого обещания</dt>
        <dd>{cohort.afterFirstPromise}</dd>
        <dt>Приёмки, в том числе поздние</dt>
        <dd>
          {cohort.accepted}, из них {cohort.acceptedLate}
        </dd>
        <dt>Отказы, в том числе поздние</dt>
        <dd>
          {cohort.refused}, из них {cohort.refusedLate}
        </dd>
        <dt>Медиана длительности до приёмки</dt>
        <dd>{median(cohort.medianAcceptedHours)}</dd>
        <dt>Медиана длительности до отказа</dt>
        <dd>{median(cohort.medianRefusedHours)}</dd>
        <dt>Возвраты</dt>
        <dd>{cohort.returns}</dd>
        <dt>Переносы</dt>
        <dd>{cohort.reschedules}</dd>
      </dl>
    </section>
  );
}
