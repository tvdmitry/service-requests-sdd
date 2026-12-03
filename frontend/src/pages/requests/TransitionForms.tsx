import { useEffect, useRef, useState, type FormEvent } from "react";
import { ApiError } from "../../shared/api/http";
import {
  isUuid,
  newIdempotencyKey,
  requestsApi,
  type CommentVisibility,
  type Detail,
  type RequestAction,
  type RequestCommand,
} from "../../shared/api/requests";
import { sessionApi } from "../../shared/api/session";
import { localDate, parseLocalDate } from "./requestForm";
import { useRequestSession } from "./useRequestResource";

type Intent = { key: string; command: RequestCommand };
type ActionLabel = { button: string; field?: string };
type Field = "text" | "reason" | "proposedDueAt";

const labels: Record<RequestAction, ActionLabel> = {
  ask: { button: "Запросить уточнение", field: "Вопрос" },
  answer: { button: "Отправить ответ", field: "Ответ на уточнение" },
  submit_result: { button: "Передать результат", field: "Текст результата" },
  accept: { button: "Принять результат" },
  return: { button: "Вернуть на доработку", field: "Причина возврата" },
  refuse: { button: "Отказать", field: "Причина отказа" },
  confirm_requested_due: { button: "Подтвердить запрошенный срок" },
  propose_due: { button: "Предложить срок", field: "Причина предложения" },
  approve_due: { button: "Согласовать срок" },
  reject_due: { button: "Отклонить срок" },
  comment: { button: "Добавить комментарий", field: "Комментарий" },
};

function readIntent(storageKey: string): Intent | null {
  const raw = localStorage.getItem(storageKey);
  if (!raw) return null;
  try {
    const saved: Intent | null = JSON.parse(raw);
    if (!saved || typeof saved.key !== "string" || !isUuid(saved.key))
      return null;
    const command = saved.command;
    const input = command?.input;
    if (!input) return null;
    if (command.action === "comment") {
      return "text" in input &&
        typeof input.text === "string" &&
        "visibility" in input &&
        (input.visibility === "PUBLIC" || input.visibility === "INTERNAL")
        ? saved
        : null;
    }
    if (
      !("expectedVersion" in input) ||
      !Number.isInteger(input.expectedVersion) ||
      input.expectedVersion < 1
    )
      return null;
    switch (command.action) {
      case "ask":
      case "answer":
      case "submit_result":
        return "text" in input && typeof input.text === "string" ? saved : null;
      case "accept":
        return "resultId" in input &&
          typeof input.resultId === "string" &&
          isUuid(input.resultId)
          ? saved
          : null;
      case "return":
        return "resultId" in input &&
          typeof input.resultId === "string" &&
          isUuid(input.resultId) &&
          "reason" in input &&
          typeof input.reason === "string"
          ? saved
          : null;
      case "refuse":
        return "reason" in input && typeof input.reason === "string"
          ? saved
          : null;
      case "confirm_requested_due":
        return saved;
      case "propose_due":
        return "reason" in input &&
          typeof input.reason === "string" &&
          "proposedDueAt" in input &&
          typeof input.proposedDueAt === "string" &&
          Number.isFinite(Date.parse(input.proposedDueAt))
          ? saved
          : null;
      case "approve_due":
      case "reject_due":
        return "proposalId" in input &&
          typeof input.proposalId === "string" &&
          isUuid(input.proposalId)
          ? saved
          : null;
      default:
        return null;
    }
  } catch {
    return null;
  }
}

function commandFor(
  action: RequestAction,
  detail: Detail,
  text: string,
  visibility: CommentVisibility,
  proposedDueAt: string,
): RequestCommand {
  const { version: expectedVersion, result, proposal } = detail;
  switch (action) {
    case "ask":
    case "answer":
    case "submit_result":
      return { action, input: { expectedVersion, text } };
    case "refuse":
      return { action, input: { expectedVersion, reason: text } };
    case "confirm_requested_due":
      return { action, input: { expectedVersion } };
    case "propose_due":
      return {
        action,
        input: { expectedVersion, proposedDueAt, reason: text },
      };
    case "approve_due":
    case "reject_due":
      if (!proposal) throw new Error("Карточка не содержит предложения срока.");
      return { action, input: { expectedVersion, proposalId: proposal.id } };
    case "comment":
      return { action, input: { text, visibility } };
    case "accept":
    case "return":
      if (!result) throw new Error("Карточка не содержит текущей ревизии.");
      return action === "accept"
        ? { action, input: { expectedVersion, resultId: result.id } }
        : {
            action,
            input: { expectedVersion, resultId: result.id, reason: text },
          };
  }
}

function inputText(input: RequestCommand["input"]) {
  if ("text" in input) return input.text;
  return "reason" in input ? input.reason : undefined;
}

export function TransitionForms({
  id,
  detail,
  onRefresh,
}: {
  id: string;
  detail: Detail | null;
  onRefresh: (message?: string) => void;
}) {
  const { account, onSessionEnded } = useRequestSession();
  const canWriteInternal =
    account.role === "EXECUTOR" || account.role === "SERVICE_MANAGER";
  const storageKey = `request-transition:${account.id}:${id}`;
  const [intent, setIntent] = useState(() => {
    try {
      return readIntent(storageKey);
    } catch {
      return null;
    }
  });
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState("");
  const [fieldError, setFieldError] = useState<{
    action: RequestAction;
    field: Field;
    message: string;
  }>();
  const [drafts, setDrafts] = useState<Partial<Record<RequestAction, string>>>(
    {},
  );
  const [visibility, setVisibility] = useState<CommentVisibility>("PUBLIC");
  const [dueDraft, setDueDraft] = useState("");
  const submission = useRef<AbortController | null>(null);

  useEffect(() => () => submission.current?.abort(), []);

  function clearIntent(key: string) {
    try {
      if (readIntent(storageKey)?.key === key)
        localStorage.removeItem(storageKey);
    } catch {
      // The server can replay an intent that could not be removed.
    }
    setIntent(null);
  }

  async function submit(
    event: FormEvent<HTMLFormElement>,
    action: RequestAction,
  ) {
    event.preventDefault();
    if (submission.current || !detail) return;
    const form = event.currentTarget;
    const textField =
      action === "return" || action === "refuse" || action === "propose_due"
        ? "reason"
        : "text";
    function showFieldError(field: Field, message: string) {
      setFieldError({ action, field, message });
      requestAnimationFrame(() =>
        form
          .querySelector<HTMLElement>(
            field === "proposedDueAt"
              ? 'input[type="datetime-local"]'
              : "textarea",
          )
          ?.focus(),
      );
    }
    setError("");
    setFieldError(undefined);
    const text = (drafts[action] ?? "").replace(
      /^\p{White_Space}+|\p{White_Space}+$/gu,
      "",
    );
    let attempt = intent;
    if (!attempt) {
      const offered = action === "propose_due" ? parseLocalDate(dueDraft) : "";
      if (action === "propose_due" && !offered) {
        showFieldError("proposedDueAt", "Укажите действительную дату и время.");
        return;
      }
      if (labels[action].field && (!text || Array.from(text).length > 2000)) {
        showFieldError(textField, "Введите от 1 до 2000 символов.");
        return;
      }
      try {
        const saved = readIntent(storageKey);
        if (saved) {
          setIntent(saved);
          return;
        }
        attempt = {
          key: newIdempotencyKey(),
          command: commandFor(
            action,
            detail,
            text,
            canWriteInternal ? visibility : "PUBLIC",
            offered,
          ),
        };
        localStorage.setItem(storageKey, JSON.stringify(attempt));
        setIntent(attempt);
      } catch {
        setError(
          "Не удалось подготовить отправку. Обновите карточку и проверьте доступ к хранилищу сайта.",
        );
        return;
      }
    }
    const controller = new AbortController();
    const signal = AbortSignal.any([
      controller.signal,
      AbortSignal.timeout(15_000),
    ]);
    submission.current = controller;
    setSubmitting(true);
    try {
      await requestsApi.command(
        id,
        attempt.command,
        attempt.key,
        account.id,
        signal,
      );
      if (controller.signal.aborted) return;
      clearIntent(attempt.key);
      setDrafts((previous) => ({ ...previous, [action]: "" }));
      if (action === "comment") setVisibility("PUBLIC");
      if (action === "propose_due") setDueDraft("");
      onRefresh();
    } catch (failure) {
      if (controller.signal.aborted) return;
      if (failure instanceof ApiError) {
        function restoreDraft() {
          if (!attempt) return;
          const { command } = attempt;
          setDrafts((previous) => ({
            ...previous,
            [action]: inputText(command.input) ?? text,
          }));
          if (command.action === "comment")
            setVisibility(command.input.visibility);
          if (command.action === "propose_due")
            setDueDraft(localDate(command.input.proposedDueAt));
        }
        if (failure.status === 401) {
          onSessionEnded();
          return;
        }
        if (failure.code === "FORBIDDEN") {
          const current = await sessionApi
            .me(signal)
            .catch((error: unknown) =>
              error instanceof ApiError && error.status === 401
                ? null
                : undefined,
            );
          if (controller.signal.aborted) return;
          if (current === undefined) {
            setError(
              "Не удалось проверить сеанс. Повторите отправку с сохранёнными данными.",
            );
          } else if (
            !current ||
            current.id !== account.id ||
            current.role !== account.role
          ) {
            onSessionEnded();
          } else {
            restoreDraft();
            clearIntent(attempt.key);
            onRefresh(failure.message);
          }
          return;
        }
        if (failure.status === 409 || failure.status === 404) {
          if (failure.status === 409) {
            restoreDraft();
          } else {
            setDrafts({});
            setDueDraft("");
          }
          clearIntent(attempt.key);
          onRefresh(
            failure.status === 409
              ? `${failure.message} Проверьте карточку и подтвердите новое действие.`
              : undefined,
          );
          return;
        }
        if (failure.status === 400 || failure.status === 422) {
          clearIntent(attempt.key);
          const field =
            action === "propose_due" && failure.fieldErrors.proposedDueAt
              ? "proposedDueAt"
              : textField;
          const message = failure.fieldErrors[field];
          if (message) {
            restoreDraft();
            showFieldError(field, message);
          } else setError(failure.message);
          return;
        }
        if (
          failure.status === 403 ||
          (failure.status === 503 && failure.code === "CLOCK_ROLLBACK")
        ) {
          setError(failure.message);
          return;
        }
      }
      setError(
        "Результат отправки неизвестен. Повторите отправку с сохранёнными данными.",
      );
    } finally {
      if (!controller.signal.aborted) {
        submission.current = null;
        setSubmitting(false);
      }
    }
  }

  if (!detail || account.role === "ORG_MANAGER") return null;
  const available = detail.availableActions.filter(
    (action): action is RequestAction =>
      action !== "assign" && action !== "reassign",
  );
  const savedVisibility =
    intent?.command.action === "comment"
      ? intent.command.input.visibility
      : undefined;
  if (savedVisibility === "INTERNAL" && !canWriteInternal) return null;
  const savedAction = intent?.command.action;
  if (
    ((savedAction === "confirm_requested_due" ||
      savedAction === "propose_due") &&
      account.role !== "SERVICE_MANAGER") ||
    ((savedAction === "approve_due" || savedAction === "reject_due") &&
      account.role !== "REQUESTER")
  )
    return null;
  const actions = intent ? [intent.command.action] : available;
  if (actions.length === 0) return null;
  const savedText = intent ? inputText(intent.command.input) : undefined;
  const savedDue =
    intent?.command.action === "propose_due"
      ? localDate(intent.command.input.proposedDueAt)
      : undefined;

  return (
    <section aria-labelledby="request-transitions">
      <h3 id="request-transitions">Действия по заявке</h3>
      {intent && (
        <p>Сохранённое действие: {labels[intent.command.action].button}.</p>
      )}
      {error && <p role="alert">{error}</p>}
      {actions.map((action) => {
        const { button, field } = labels[action];
        const fieldId = `transition-${action}`;
        const fieldMessage =
          fieldError?.action === action && fieldError.field !== "proposedDueAt"
            ? fieldError.message
            : undefined;
        const dueMessage =
          fieldError?.action === action && fieldError.field === "proposedDueAt"
            ? fieldError.message
            : undefined;
        return (
          <form
            key={action}
            className="request-form"
            noValidate
            onSubmit={(event) => void submit(event, action)}
          >
            {action === "propose_due" && (
              <div className="request-field">
                <label htmlFor="proposed-due-at">Предлагаемый срок</label>
                <input
                  id="proposed-due-at"
                  type="datetime-local"
                  step="0.001"
                  required
                  readOnly={Boolean(intent)}
                  aria-invalid={Boolean(dueMessage)}
                  aria-describedby={
                    dueMessage ? "proposed-due-at-error" : undefined
                  }
                  value={savedDue ?? dueDraft}
                  onChange={(event) => {
                    setDueDraft(event.target.value);
                    setFieldError(undefined);
                  }}
                />
                {dueMessage && (
                  <span id="proposed-due-at-error" role="alert">
                    {dueMessage}
                  </span>
                )}
              </div>
            )}
            {field && (
              <div className="request-field">
                <label htmlFor={fieldId}>{field}</label>
                <textarea
                  id={fieldId}
                  rows={3}
                  required
                  readOnly={Boolean(intent)}
                  aria-invalid={Boolean(fieldMessage)}
                  aria-describedby={
                    fieldMessage ? `${fieldId}-error` : undefined
                  }
                  value={savedText ?? drafts[action] ?? ""}
                  onChange={(event) => {
                    setDrafts({ ...drafts, [action]: event.target.value });
                    setFieldError(undefined);
                  }}
                />
                {fieldMessage && (
                  <span id={`${fieldId}-error`} role="alert">
                    {fieldMessage}
                  </span>
                )}
              </div>
            )}
            {action === "comment" && canWriteInternal && (
              <div className="request-field">
                <label htmlFor="comment-visibility">
                  Видимость комментария
                </label>
                <select
                  id="comment-visibility"
                  disabled={Boolean(intent)}
                  value={savedVisibility ?? visibility}
                  onChange={(event) =>
                    setVisibility(
                      event.target.value === "INTERNAL" ? "INTERNAL" : "PUBLIC",
                    )
                  }
                >
                  <option value="PUBLIC">Публичный</option>
                  <option value="INTERNAL">Внутренний</option>
                </select>
              </div>
            )}
            <button type="submit" disabled={submitting}>
              {submitting
                ? "Отправляем…"
                : intent
                  ? "Повторить отправку"
                  : button}
            </button>
          </form>
        );
      })}
    </section>
  );
}
