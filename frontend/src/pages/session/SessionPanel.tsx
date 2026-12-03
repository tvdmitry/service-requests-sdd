import {
  useCallback,
  useEffect,
  useRef,
  useState,
  type FormEvent,
} from "react";
import { flushSync } from "react-dom";
import { Link, Outlet, useLocation } from "react-router";
import { ApiError, errorMessage } from "../../shared/api/http";
import {
  roleNames,
  sessionApi,
  type Account,
  type Assignees,
  type Catalog,
} from "../../shared/api/session";
import { requestListTitle } from "../requests/RequestPages";

function unauthorized(error: unknown) {
  return error instanceof ApiError && error.status === 401;
}

export function SessionPanel() {
  const { pathname } = useLocation();
  const [account, setAccount] = useState<Account | null>(null);
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState("");
  const [pending, setPending] = useState(false);
  const [verified, setVerified] = useState(false);
  const [foreground, setForeground] = useState(true);
  const verification = useRef<AbortController | null>(null);
  const sessionChanges = useRef<BroadcastChannel | null>(null);

  const cancelVerification = useCallback(() => {
    verification.current?.abort();
    verification.current = null;
  }, []);

  const confirmSession = useCallback(
    (current: Account | null) => {
      cancelVerification();
      setAccount(current);
      setVerified(true);
    },
    [cancelVerification],
  );

  const verifySession = useCallback(
    (notice = "") => {
      cancelVerification();
      const request = new AbortController();
      verification.current = request;
      setVerified(false);
      setError("");
      const signal = AbortSignal.any([
        request.signal,
        AbortSignal.timeout(10_000),
      ]);
      void sessionApi.me(signal).then(
        (me) => {
          if (request.signal.aborted) return;
          confirmSession(me);
          setError(notice);
        },
        (failure: unknown) => {
          if (request.signal.aborted) return;
          if (unauthorized(failure)) confirmSession(null);
          else setError(errorMessage(failure));
        },
      );
    },
    [cancelVerification, confirmSession],
  );

  useEffect(() => {
    const changes = new BroadcastChannel("service-requests:session");
    sessionChanges.current = changes;
    const suspend = () => flushSync(() => setForeground(false));
    const resume = () => {
      if (document.visibilityState === "hidden") return;
      flushSync(() => {
        setForeground(true);
        verifySession();
      });
    };
    const visibilityChanged = () => {
      if (document.visibilityState === "hidden") suspend();
      else if (document.hasFocus()) resume();
    };
    const pageShown = (event: PageTransitionEvent) => {
      if (event.persisted) resume();
    };
    // The signal invalidates the view. Only the server can confirm the account.
    const sessionChanged = () => flushSync(() => verifySession());
    changes.addEventListener("message", sessionChanged);
    window.addEventListener("blur", suspend);
    window.addEventListener("focus", resume);
    window.addEventListener("pagehide", suspend);
    window.addEventListener("pageshow", pageShown);
    document.addEventListener("visibilitychange", visibilityChanged);
    verifySession();
    return () => {
      changes.close();
      sessionChanges.current = null;
      window.removeEventListener("blur", suspend);
      window.removeEventListener("focus", resume);
      window.removeEventListener("pagehide", suspend);
      window.removeEventListener("pageshow", pageShown);
      document.removeEventListener("visibilitychange", visibilityChanged);
      cancelVerification();
    };
  }, [cancelVerification, verifySession]);

  const sessionEnded = useCallback(() => {
    confirmSession(null);
    setError("Сеанс завершён. Войдите снова.");
  }, [confirmSession]);

  async function login(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setError("");
    setPending(true);
    setPassword("");
    try {
      confirmSession(await sessionApi.login(username, password));
      sessionChanges.current?.postMessage(null);
    } catch (failure) {
      setError(errorMessage(failure));
    } finally {
      setPending(false);
    }
  }

  async function logout() {
    setError("");
    setPending(true);
    try {
      await sessionApi.logout();
      confirmSession(null);
      sessionChanges.current?.postMessage(null);
    } catch (failure) {
      if (unauthorized(failure)) sessionEnded();
      else setError(errorMessage(failure));
    } finally {
      setPending(false);
    }
  }

  return (
    <section className="session-panel" aria-label="Учётная запись">
      {error && <p role="alert">{error}</p>}
      {!verified &&
        (error ? (
          <button type="button" onClick={() => verifySession()}>
            Повторить проверку сеанса
          </button>
        ) : (
          <p>Проверяем сеанс…</p>
        ))}
      {verified && account === null && (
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
        <div hidden={!foreground || !verified}>
          <h2>{account.displayName}</h2>
          <p>{roleNames[account.role]}</p>
          <button
            disabled={pending}
            type="button"
            onClick={() => void logout()}
          >
            Выйти
          </button>
          <nav className="request-nav" aria-label="Заявки">
            <Link to="/requests">{requestListTitle(account.role)}</Link>
            {account.role === "ORG_MANAGER" && (
              <Link to="/reports/overview">Сводка</Link>
            )}
            {account.role === "REQUESTER" && (
              <Link to="/requests/new">Создать заявку</Link>
            )}
          </nav>
          {pathname === "/" &&
            (account.role === "REQUESTER" ||
              account.role === "SERVICE_MANAGER") && (
              <RoleCatalog
                key={account.id}
                role={account.role}
                onSessionEnded={sessionEnded}
              />
            )}
          <Outlet
            key={`${account.id}:${account.role}`}
            context={{
              account,
              onSessionEnded: sessionEnded,
              onVerifySession: verifySession,
            }}
          />
        </div>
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
        else setError(errorMessage(failure));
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
