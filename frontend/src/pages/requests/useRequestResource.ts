import { useEffect, useState } from "react";
import { useOutletContext } from "react-router";
import { ApiError } from "../../shared/api/http";
import type { Account } from "../../shared/api/session";

export function useRequestSession() {
  return useOutletContext<{
    account: Account;
    onSessionEnded: () => void;
    onVerifySession: (notice: string) => void;
  }>();
}

export function useRequestResource<T>(
  load: (signal: AbortSignal) => Promise<T>,
) {
  const { onSessionEnded } = useRequestSession();
  const [attempt, setAttempt] = useState(0);
  const [state, setState] = useState<{
    load: typeof load;
    attempt: number;
    result: { data: T } | { error: unknown };
  }>();

  useEffect(() => {
    const request = new AbortController();
    const signal = AbortSignal.any([
      request.signal,
      AbortSignal.timeout(10_000),
    ]);
    void load(signal).then(
      (data) => {
        if (!request.signal.aborted)
          setState({ load, attempt, result: { data } });
      },
      (error: unknown) => {
        if (request.signal.aborted) return;
        if (error instanceof ApiError && error.status === 401) onSessionEnded();
        else setState({ load, attempt, result: { error } });
      },
    );
    return () => request.abort();
  }, [load, attempt, onSessionEnded]);

  return {
    result:
      state?.load === load && state.attempt === attempt
        ? state.result
        : undefined,
    reload: () => setAttempt((previous) => previous + 1),
  };
}
