import {
  useEffect,
  useRef,
  useState,
  type FormEvent,
  type ReactNode,
} from "react";
import { useNavigate } from "react-router";
import { ApiError, errorMessage } from "../../shared/api/http";
import { requestsApi } from "../../shared/api/requests";
import { sessionApi, type Catalog } from "../../shared/api/session";
import {
  formFields,
  issueTypes,
  newIntent,
  readIntent,
  validateForm,
  type FormFields,
} from "./requestForm";
import { useRequestResource, useRequestSession } from "./useRequestResource";

const fieldLabels: Record<keyof FormFields, string> = {
  projectId: "Проект",
  serviceCode: "Услуга",
  description: "Описание",
  requestedDueAt: "Готовность к",
  "details.issueType": "Тип проблемы",
  "details.locationOrSystem": "Место или система",
  "details.impact": "Влияние",
  "details.pickup": "Откуда",
  "details.destination": "Куда",
  "details.tripAt": "Время поездки",
  "details.passengerCount": "Пассажиры",
};
const resolvedFailures = new Set([
  "BAD_REQUEST",
  "VALIDATION_FAILED",
  "IDEMPOTENCY_CONFLICT",
  "NOT_FOUND",
]);

export function CreateRequestPage() {
  const { account } = useRequestSession();
  if (account.role !== "REQUESTER") {
    return <p role="alert">Создание заявки доступно заявителю.</p>;
  }
  return (
    <RequestCatalog
      key={account.id}
      storageKey={`service-requests:create:${account.id}`}
    />
  );
}

function RequestCatalog({ storageKey }: { storageKey: string }) {
  const { result, reload } = useRequestResource(sessionApi.catalog);
  return (
    <section className="request-page">
      <h2>Новая заявка</h2>
      {!result ? (
        <p>Загружаем проекты и услуги…</p>
      ) : "error" in result ? (
        <>
          <p role="alert">{errorMessage(result.error)}</p>
          <button type="button" onClick={reload}>
            Обновить каталог
          </button>
        </>
      ) : (
        <RequestForm catalog={result.data} storageKey={storageKey} />
      )}
    </section>
  );
}

function loadInitialIntent(storageKey: string) {
  try {
    return { intent: readIntent(storageKey), error: "" };
  } catch {
    return {
      intent: null,
      error:
        "Хранилище браузера недоступно. Разрешите сохранение данных сайта для отправки заявки.",
    };
  }
}

function RequestForm({
  catalog,
  storageKey,
}: {
  catalog: Catalog;
  storageKey: string;
}) {
  const navigate = useNavigate();
  const { account, onSessionEnded } = useRequestSession();
  const [initial] = useState(() => loadInitialIntent(storageKey));
  const [intent, setIntent] = useState(initial.intent);
  const [fields, setFields] = useState(() => formFields(initial.intent?.input));
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [submittedErrors, setSubmittedErrors] = useState<
    Record<string, string>
  >({});
  const [error, setError] = useState(initial.error);
  const [pending, setPending] = useState(false);
  const submission = useRef<AbortController | null>(null);
  const form = useRef<HTMLFormElement>(null);

  useEffect(() => () => submission.current?.abort(), []);

  useEffect(() => {
    if (pending) return;
    for (const name of Object.keys(fieldLabels)) {
      if (!submittedErrors[name]) continue;
      const element = form.current?.elements.namedItem(name);
      if (element instanceof HTMLElement) {
        element.focus();
        break;
      }
    }
  }, [submittedErrors, pending]);

  function showFieldErrors(fields: Record<string, string>) {
    setErrors(fields);
    setSubmittedErrors(fields);
  }

  function update(name: keyof FormFields, value: string) {
    setFields((previous) => ({ ...previous, [name]: value }));
    if (errors[name] || name === "serviceCode") {
      setErrors((previous) =>
        Object.fromEntries(
          Object.entries(previous).filter(
            ([field]) =>
              field !== name &&
              !(name === "serviceCode" && field.startsWith("details.")),
          ),
        ),
      );
    }
  }

  function clearIntent(key: string) {
    try {
      if (readIntent(storageKey)?.key === key)
        localStorage.removeItem(storageKey);
    } catch {
      // A stale local intent can safely be retried if the browser blocks removal.
    }
    setIntent(null);
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (submission.current) return;
    setError("");
    showFieldErrors({});

    let attempt = intent;
    if (!attempt) {
      const validation = validateForm(fields, Date.now());
      if ("errors" in validation) {
        showFieldErrors(validation.errors);
        return;
      }
      try {
        const saved = readIntent(storageKey);
        if (saved) {
          setIntent(saved);
          setFields(formFields(saved.input));
          return;
        }
        attempt = newIntent(validation.input);
        localStorage.setItem(storageKey, JSON.stringify(attempt));
        setIntent(attempt);
      } catch {
        setError(
          "Не удалось сохранить отправку в браузере. Проверьте доступ к хранилищу сайта.",
        );
        return;
      }
    }

    const request = new AbortController();
    submission.current = request;
    setPending(true);
    try {
      const signal = AbortSignal.any([
        request.signal,
        AbortSignal.timeout(15_000),
      ]);
      const result = await requestsApi.create(
        attempt.key,
        attempt.input,
        account.id,
        signal,
      );
      if (request.signal.aborted) return;
      clearIntent(attempt.key);
      void navigate(`/requests/${result.requestId}`);
    } catch (failure) {
      if (request.signal.aborted) return;
      if (
        failure instanceof ApiError &&
        (failure.status === 401 || failure.code === "FORBIDDEN")
      ) {
        onSessionEnded();
      } else if (
        failure instanceof ApiError &&
        resolvedFailures.has(failure.code)
      ) {
        clearIntent(attempt.key);
        showFieldErrors(failure.fieldErrors);
        setError(
          failure.code === "IDEMPOTENCY_CONFLICT"
            ? `${failure.message} Проверьте список заявок перед новой отправкой.`
            : failure.message,
        );
      } else if (failure instanceof ApiError && failure.status === 403) {
        setError(failure.message);
      } else {
        setError(
          "Результат отправки неизвестен. Повторите отправку с сохранёнными данными.",
        );
      }
    } finally {
      submission.current = null;
      if (!request.signal.aborted) setPending(false);
    }
  }

  function control(name: keyof FormFields) {
    const errorId = `request-${name}-error`;
    const describedBy = errors[name] ? errorId : undefined;
    return {
      id: `request-${name}`,
      name,
      value: fields[name],
      required: true,
      "aria-invalid": errors[name] ? true : undefined,
      "aria-describedby": describedBy,
      onChange: (
        event: React.ChangeEvent<
          HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement
        >,
      ) => update(name, event.target.value),
    };
  }

  function field(name: keyof FormFields, input: ReactNode) {
    return (
      <div className="request-field">
        <label htmlFor={`request-${name}`}>{fieldLabels[name]}</label>
        {input}
        {errors[name] && (
          <span className="field-error" id={`request-${name}-error`}>
            {errors[name]}
          </span>
        )}
      </div>
    );
  }

  const projects = catalog.projects;
  const services = catalog.services;
  const unavailable = !projects.length || !services.length;
  const timezone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  const it = fields.serviceCode === "IT_SUPPORT";
  const transport = fields.serviceCode === "TRANSPORT";

  return (
    <form
      className="request-form"
      noValidate
      ref={form}
      onSubmit={(event) => void submit(event)}
    >
      {error && <p role="alert">{error}</p>}
      {intent && !pending && (
        <p role="status">
          Сохранена предыдущая отправка. Повтор использует те же данные.
        </p>
      )}
      {!intent && unavailable && (
        <p>Для создания заявки нужен доступный проект и активная услуга.</p>
      )}
      <fieldset disabled={intent !== null || pending || unavailable}>
        {field(
          "projectId",
          <select {...control("projectId")}>
            <option value="">Выберите проект</option>
            {fields.projectId &&
              !projects.some((project) => project.id === fields.projectId) && (
                <option value={fields.projectId}>Недоступный проект</option>
              )}
            {projects.map((project) => (
              <option key={project.id} value={project.id}>
                {project.name}
              </option>
            ))}
          </select>,
        )}
        {field(
          "serviceCode",
          <select {...control("serviceCode")}>
            <option value="">Выберите услугу</option>
            {fields.serviceCode &&
              !services.some(
                (service) => service.code === fields.serviceCode,
              ) && (
                <option value={fields.serviceCode}>Недоступная услуга</option>
              )}
            {services.map((service) => (
              <option key={service.code} value={service.code}>
                {service.name}
              </option>
            ))}
          </select>,
        )}
        {field(
          "description",
          <textarea {...control("description")} rows={4} />,
        )}
        {field(
          "requestedDueAt",
          <input {...control("requestedDueAt")} type="datetime-local" />,
        )}
        <p className="request-hint">Часовой пояс: {timezone}</p>
        {it && (
          <>
            {field(
              "details.issueType",
              <select {...control("details.issueType")}>
                <option value="">Выберите тип проблемы</option>
                {Object.entries(issueTypes).map(([code, label]) => (
                  <option key={code} value={code}>
                    {label}
                  </option>
                ))}
              </select>,
            )}
            {field(
              "details.locationOrSystem",
              <input {...control("details.locationOrSystem")} />,
            )}
            {field(
              "details.impact",
              <textarea {...control("details.impact")} rows={3} />,
            )}
          </>
        )}
        {transport && (
          <>
            {field("details.pickup", <input {...control("details.pickup")} />)}
            {field(
              "details.destination",
              <input {...control("details.destination")} />,
            )}
            {field(
              "details.tripAt",
              <input {...control("details.tripAt")} type="datetime-local" />,
            )}
            {field(
              "details.passengerCount",
              <input
                {...control("details.passengerCount")}
                type="number"
                min={1}
                max={50}
                step={1}
              />,
            )}
          </>
        )}
      </fieldset>
      <button type="submit" disabled={pending || (!intent && unavailable)}>
        {pending
          ? "Отправляем…"
          : intent
            ? "Повторить отправку"
            : "Отправить заявку"}
      </button>
    </form>
  );
}
