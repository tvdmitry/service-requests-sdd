import { useEffect, useState, type ReactNode } from "react";
import { checkReadiness } from "../../shared/api/readiness";

export function StatusPage({ children }: { children?: ReactNode }) {
  const [attempt, setAttempt] = useState(0);
  const [state, setState] = useState<"loading" | "ready" | "unavailable">(
    "loading",
  );

  useEffect(() => {
    const request = new AbortController();
    const signal = AbortSignal.any([
      request.signal,
      AbortSignal.timeout(10_000),
    ]);
    void checkReadiness(signal).then(
      (ready) => {
        if (!request.signal.aborted) setState(ready ? "ready" : "unavailable");
      },
      () => {
        if (!request.signal.aborted) setState("unavailable");
      },
    );
    return () => request.abort();
  }, [attempt]);

  return (
    <main>
      <h1>Заявки внутренних служб</h1>
      <p role="status" data-state={state}>
        {
          {
            loading: "Проверяем доступность сервера…",
            ready: "Сервер готов к работе",
            unavailable: "Сервер временно недоступен",
          }[state]
        }
      </p>
      <button
        disabled={state === "loading"}
        onClick={() => {
          setState("loading");
          setAttempt((previous) => previous + 1);
        }}
      >
        Проверить снова
      </button>
      {children}
    </main>
  );
}
