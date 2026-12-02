import { useEffect, useRef, useState, type FormEvent } from "react";
import { ApiError } from "../../shared/api/http";
import {
  isUuid,
  newIdempotencyKey,
  requestsApi,
  type Detail,
  type TransitionAction,
  type TransitionCommand,
} from "../../shared/api/requests";
import { sessionApi } from "../../shared/api/session";
import { useRequestSession } from "./useRequestResource";

type Intent = { key: string; command: TransitionCommand };
type ActionLabel = { button: string; field?: string };

const labels: Record<TransitionAction, ActionLabel> = {
  ask: { button: "Запросить уточнение", field: "Вопрос" },
  answer: { button: "Отправить ответ", field: "Ответ на уточнение" },
  submit_result: { button: "Передать результат", field: "Текст результата" },
  accept: { button: "Принять результат" },
  return: { button: "Вернуть на доработку", field: "Причина возврата" },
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
    if (
      !input ||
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
      default:
        return null;
    }
  } catch {
    return null;
  }
}

function commandFor(
  action: TransitionAction,
  detail: Detail,
  text: string,
): TransitionCommand {
  const { version: expectedVersion, result } = detail;
  switch (action) {
    case "ask":
    case "answer":
    case "submit_result":
      return { action, input: { expectedVersion, text } };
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

function inputText(input: TransitionCommand["input"]) {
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
    action: TransitionAction;
    message: string;
  }>();
  const [drafts, setDrafts] = useState<
    Partial<Record<TransitionAction, string>>
  >({});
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
    action: TransitionAction,
  ) {
    event.preventDefault();
    if (submission.current || !detail) return;
    const input = event.currentTarget.querySelector("textarea");
    setError("");
    setFieldError(undefined);
    const text = drafts[action] ?? "";
    let attempt = intent;
    if (!attempt) {
      if (labels[action].field && !text.trim()) {
        setFieldError({ action, message: "Введите текст." });
        input?.focus();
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
          command: commandFor(action, detail, text),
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
      await requestsApi.transition(
        id,
        attempt.command,
        attempt.key,
        account.id,
        signal,
      );
      if (controller.signal.aborted) return;
      clearIntent(attempt.key);
      setDrafts({});
      onRefresh();
    } catch (failure) {
      if (controller.signal.aborted) return;
      if (failure instanceof ApiError) {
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
            setDrafts({
              ...drafts,
              [action]: inputText(attempt.command.input) ?? text,
            });
            clearIntent(attempt.key);
            onRefresh(failure.message);
          }
          return;
        }
        if (failure.status === 409 || failure.status === 404) {
          if (failure.status === 409) {
            setDrafts({
              ...drafts,
              [action]: inputText(attempt.command.input) ?? text,
            });
          } else {
            setDrafts({});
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
          const field = action === "return" ? "reason" : "text";
          const message = failure.fieldErrors[field];
          if (message) {
            setDrafts({
              ...drafts,
              [action]: inputText(attempt.command.input) ?? text,
            });
            setFieldError({ action, message });
            requestAnimationFrame(() => input?.focus());
          } else setError(failure.message);
          return;
        }
        if (failure.status === 403) {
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

  if (!detail) return null;
  const available = detail.availableActions.filter(
    (action): action is TransitionAction =>
      action !== "assign" && action !== "reassign",
  );
  const actions = intent ? [intent.command.action] : available;
  if (actions.length === 0) return null;
  const savedText = intent ? inputText(intent.command.input) : undefined;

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
          fieldError?.action === action ? fieldError.message : undefined;
        return (
          <form
            key={action}
            className="request-form"
            noValidate
            onSubmit={(event) => void submit(event, action)}
          >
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
