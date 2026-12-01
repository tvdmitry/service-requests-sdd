import { useCallback, useEffect, useState, type FormEvent } from "react";
import {
  sessionApi,
  SessionApiError,
  type Account,
  type Assignees,
  type Catalog,
  type Role,
} from "../../shared/api/session";

const roleNames: Record<Role, string> = {
  REQUESTER: "Заявитель",
  EXECUTOR: "Исполнитель",
  SERVICE_MANAGER: "Руководитель службы",
  ORG_MANAGER: "Руководитель организации",
};

function message(error: unknown) {
  return error instanceof SessionApiError
    ? error.message
    : "Не удалось связаться с сервером. Попробуйте ещё раз.";
}

function unauthorized(error: unknown) {
  return error instanceof SessionApiError && error.status === 401;
}

export function SessionPanel() {
  const [account, setAccount] = useState<Account | null>();
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState("");
  const [pending, setPending] = useState(false);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const request = new AbortController();
    void sessionApi.me(request.signal).then(
      (me) => {
        if (!request.signal.aborted) setAccount(me);
      },
      (failure: unknown) => {
        if (request.signal.aborted) return;
        if (unauthorized(failure)) setAccount(null);
        else setError(message(failure));
      },
    );
    return () => request.abort();
  }, [attempt]);

  const sessionEnded = useCallback(() => {
    setAccount(null);
    setError("Сеанс завершён. Войдите снова.");
  }, []);

  async function login(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setError("");
    setPending(true);
    setPassword("");
    try {
      setAccount(await sessionApi.login(username, password));
    } catch (failure) {
      setError(message(failure));
    } finally {
      setPending(false);
    }
  }

  async function logout() {
    setError("");
    setPending(true);
    try {
      await sessionApi.logout();
      setAccount(null);
    } catch (failure) {
      if (unauthorized(failure)) sessionEnded();
      else setError(message(failure));
    } finally {
      setPending(false);
    }
  }

  return (
    <section className="session-panel" aria-label="Учётная запись">
      {error && <p role="alert">{error}</p>}
      {account === undefined &&
        (error ? (
          <button
            type="button"
            onClick={() => {
              setError("");
              setAttempt((previous) => previous + 1);
            }}
          >
            Повторить проверку сеанса
          </button>
        ) : (
          <p>Проверяем сеанс…</p>
        ))}
      {account === null && (
        <form className="login-form" onSubmit={(event) => void login(event)}>
          <h2>Вход</h2>
          <label>
            Логин
            <input
              required
              autoComplete="username"
              maxLength={100}
              value={username}
              onChange={(event) => setUsername(event.target.value)}
            />
          </label>
          <label>
            Пароль
            <input
              required
              type="password"
              autoComplete="current-password"
              maxLength={72}
              value={password}
              onChange={(event) => setPassword(event.target.value)}
            />
          </label>
          <button disabled={pending} type="submit">
            Войти
          </button>
        </form>
      )}
      {account && (
        <>
          <h2>{account.displayName}</h2>
          <p>{roleNames[account.role]}</p>
          <button
            disabled={pending}
            type="button"
            onClick={() => void logout()}
          >
            Выйти
          </button>
          {(account.role === "REQUESTER" ||
            account.role === "SERVICE_MANAGER") && (
            <RoleCatalog
              key={account.id}
              role={account.role}
              onSessionEnded={sessionEnded}
            />
          )}
        </>
      )}
    </section>
  );
}

function RoleCatalog({
  role,
  onSessionEnded,
}: {
  role: "REQUESTER" | "SERVICE_MANAGER";
  onSessionEnded: () => void;
}) {
  const [data, setData] = useState<Catalog | Assignees>();
  const [error, setError] = useState("");
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const request = new AbortController();
    const load =
      role === "REQUESTER" ? sessionApi.catalog : sessionApi.assignees;
    void load(request.signal).then(
      (catalog) => {
        if (!request.signal.aborted) setData(catalog);
      },
      (failure: unknown) => {
        if (request.signal.aborted) return;
        if (unauthorized(failure)) onSessionEnded();
        else setError(message(failure));
      },
    );
    return () => request.abort();
  }, [role, onSessionEnded, attempt]);

  if (error) {
    return (
      <>
        <p role="alert">{error}</p>
        <button
          type="button"
          onClick={() => {
            setError("");
            setAttempt((previous) => previous + 1);
          }}
        >
          Повторить загрузку каталога
        </button>
      </>
    );
  }
  if (!data) return <p>Загружаем каталог…</p>;

  if ("assignees" in data) {
    return (
      <>
        <h3>Исполнители службы</h3>
        {data.assignees.length ? (
          <ul>
            {data.assignees.map((assignee) => (
              <li key={assignee.id}>{assignee.displayName}</li>
            ))}
          </ul>
        ) : (
          <p>В службе нет активных исполнителей.</p>
        )}
      </>
    );
  }

  return (
    <>
      <h3>Доступные проекты</h3>
      {data.projects.length ? (
        <ul>
          {data.projects.map((project) => (
            <li key={project.id}>{project.name}</li>
          ))}
        </ul>
      ) : (
        <p>Нет доступных проектов.</p>
      )}
      <h3>Услуги</h3>
      {data.services.length ? (
        <ul>
          {data.services.map((service) => (
            <li key={service.code}>{service.name}</li>
          ))}
        </ul>
      ) : (
        <p>Нет активных услуг.</p>
      )}
    </>
  );
}
