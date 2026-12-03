import { useEffect, useRef, useState, type FormEvent } from "react";
import { ApiError, errorMessage } from "../../shared/api/http";
import {
  isUuid,
  newIdempotencyKey,
  requestsApi,
  type AssignmentAction,
  type AssignmentInput,
} from "../../shared/api/requests";
import { sessionApi } from "../../shared/api/session";
import { useRequestResource, useRequestSession } from "./useRequestResource";

type Intent = {
  key: string;
  action: AssignmentAction;
  input: AssignmentInput;
  displayName: string;
};

function readIntent(storageKey: string): Intent | null {
  const raw = localStorage.getItem(storageKey);
  if (!raw) return null;
  try {
    const saved: Intent | null = JSON.parse(raw);
    if (
      saved &&
      typeof saved.key === "string" &&
      isUuid(saved.key) &&
      (saved.action === "assign" || saved.action === "reassign") &&
      typeof saved.input?.assigneeId === "string" &&
      isUuid(saved.input.assigneeId) &&
      Number.isInteger(saved.input.expectedVersion) &&
      saved.input.expectedVersion > 0 &&
      typeof saved.displayName === "string"
    ) {
      return saved;
    }
    return null;
  } catch {
    return null;
  }
}

export function AssignmentForm({
  action,
  id,
  version,
  onRefresh,
}: {
  action: AssignmentAction;
  id: string;
  version: number;
  onRefresh: (conflict?: string) => void;
}) {
  const { account, onSessionEnded, onVerifySession } = useRequestSession();
  const storageKey = `request-assignment:${account.id}:${id}`;
  const { result, reload } = useRequestResource(sessionApi.assignees);
  const [intent, setIntent] = useState(() => {
    try {
      return readIntent(storageKey);
    } catch {
      return null;
    }
  });
  const [assigneeId, setAssigneeId] = useState("");
  const [fieldError, setFieldError] = useState("");
  const [error, setError] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const submission = useRef<AbortController | null>(null);
  const select = useRef<HTMLSelectElement>(null);
  const candidates = result && "data" in result ? result.data.assignees : [];

  useEffect(() => () => submission.current?.abort(), []);

  useEffect(() => {
    if (fieldError && !submitting) select.current?.focus();
  }, [fieldError, submitting]);

  function clearIntent(key: string) {
    try {
      if (readIntent(storageKey)?.key === key)
        localStorage.removeItem(storageKey);
    } catch {
      // Replaying the saved intent is safe if removal is unavailable.
    }
    setIntent(null);
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (submission.current) return;
    setError("");
    setFieldError("");
    let attempt = intent;
    if (!attempt) {
      const candidate = candidates.find(({ id }) => id === assigneeId);
      if (!candidate) {
        setFieldError("Выберите исполнителя.");
        select.current?.focus();
        return;
      }
      try {
        const saved = readIntent(storageKey);
        if (saved) {
          setIntent(saved);
          setAssigneeId(saved.input.assigneeId);
          return;
        }
        attempt = {
          key: newIdempotencyKey(),
          action,
          input: { assigneeId, expectedVersion: version },
          displayName: candidate.displayName,
        };
        localStorage.setItem(storageKey, JSON.stringify(attempt));
        setIntent(attempt);
      } catch {
        setError(
          "Не удалось сохранить отправку в браузере. Проверьте доступ к хранилищу сайта.",
        );
        return;
      }
    }
    const controller = new AbortController();
    submission.current = controller;
    setSubmitting(true);
    try {
      const signal = AbortSignal.any([
        controller.signal,
        AbortSignal.timeout(15_000),
      ]);
      await requestsApi.assign(
        id,
        attempt.action,
        attempt.key,
        attempt.input,
        account.id,
        signal,
      );
      if (controller.signal.aborted) return;
      clearIntent(attempt.key);
      onRefresh();
    } catch (failure) {
      if (controller.signal.aborted) return;
      if (failure instanceof ApiError && failure.status === 401) {
        onSessionEnded();
      } else if (failure instanceof ApiError && failure.code === "FORBIDDEN") {
        clearIntent(attempt.key);
        onVerifySession(failure.message);
        onRefresh();
      } else if (failure instanceof ApiError && failure.status === 409) {
        clearIntent(attempt.key);
        onRefresh(
          `${failure.message} Проверьте карточку и подтвердите новое действие.`,
        );
      } else if (failure instanceof ApiError && failure.status === 404) {
        clearIntent(attempt.key);
        onRefresh();
      } else if (
        failure instanceof ApiError &&
        (failure.status === 422 || failure.status === 400)
      ) {
        clearIntent(attempt.key);
        setAssigneeId(attempt.input.assigneeId);
        if (failure.fieldErrors.assigneeId)
          setFieldError(failure.fieldErrors.assigneeId);
        else setError(failure.message);
      } else if (
        failure instanceof ApiError &&
        (failure.status === 403 ||
          (failure.status === 503 && failure.code === "CLOCK_ROLLBACK"))
      ) {
        setError(failure.message);
      } else {
        setError(
          "Результат отправки неизвестен. Повторите отправку с сохранёнными данными.",
        );
      }
    } finally {
      if (!controller.signal.aborted) {
        submission.current = null;
        setSubmitting(false);
      }
    }
  }

  const activeAction = intent?.action ?? action;
  const title =
    activeAction === "assign"
      ? "Назначение исполнителя"
      : "Переназначение исполнителя";

  return (
    <section aria-labelledby="assignment-heading">
      <h3 id="assignment-heading">{title}</h3>
      {intent ? (
        <p>Проверьте исход сохранённой отправки перед новым назначением.</p>
      ) : !result ? (
        <p role="status">Загружаем исполнителей…</p>
      ) : "error" in result ? (
        <>
          <p role="alert">{errorMessage(result.error)}</p>
          <button type="button" onClick={reload}>
            Обновить список исполнителей
          </button>
        </>
      ) : candidates.length === 0 ? (
        <>
          <p>В службе нет активных исполнителей.</p>
          <button type="button" onClick={reload}>
            Обновить список исполнителей
          </button>
        </>
      ) : null}
      {(intent || candidates.length > 0) && (
        <form
          className="request-form"
          noValidate
          onSubmit={(event) => void submit(event)}
        >
          <fieldset>
            <div className="request-field">
              <label htmlFor="assignment-assignee">Исполнитель</label>
              <select
                ref={select}
                id="assignment-assignee"
                name="assigneeId"
                required
                disabled={Boolean(intent)}
                aria-invalid={Boolean(fieldError)}
                aria-describedby={fieldError ? "assignment-error" : undefined}
                value={intent?.input.assigneeId ?? assigneeId}
                onChange={(event) => {
                  setAssigneeId(event.target.value);
                  setFieldError("");
                }}
              >
                {intent ? (
                  <option value={intent.input.assigneeId}>
                    {intent.displayName}
                  </option>
                ) : (
                  <>
                    <option value="">Выберите исполнителя</option>
                    {candidates.map((candidate) => (
                      <option key={candidate.id} value={candidate.id}>
                        {candidate.displayName}
                      </option>
                    ))}
                  </>
                )}
              </select>
            </div>
            {fieldError && (
              <span id="assignment-error" className="field-error" role="alert">
                {fieldError}
              </span>
            )}
          </fieldset>
          {error && <p role="alert">{error}</p>}
          <button type="submit" disabled={submitting}>
            {submitting
              ? "Отправляем…"
              : intent
                ? "Повторить отправку"
                : action === "assign"
                  ? "Назначить исполнителя"
                  : "Переназначить исполнителя"}
          </button>
        </form>
      )}
    </section>
  );
}
