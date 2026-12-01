export type Role = "REQUESTER" | "EXECUTOR" | "SERVICE_MANAGER" | "ORG_MANAGER";

export type Account = { id: string; displayName: string; role: Role };
export type Catalog = {
  projects: { id: string; name: string }[];
  services: { code: string; name: string }[];
};
export type Assignees = { assignees: { id: string; displayName: string }[] };

export class SessionApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
  ) {
    super(message);
  }
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(path, {
    credentials: "same-origin",
    cache: "no-store",
    ...init,
  });
  if (response.status === 204) return undefined as T;
  const body: unknown = await response.json().catch(() => undefined);
  if (!response.ok) {
    const error = body && typeof body === "object" ? body : {};
    throw new SessionApiError(
      response.status,
      "code" in error && typeof error.code === "string" ? error.code : "",
      "message" in error && typeof error.message === "string"
        ? error.message
        : "Сервер не смог обработать запрос.",
    );
  }
  if (body === undefined) throw new Error("Сервер вернул нечитаемый ответ.");
  return body as T;
}

async function changeSession<T>(path: string, body?: object): Promise<T> {
  async function submit() {
    const { token } = await request<{ token: string }>("/api/auth/csrf");
    const headers = new Headers({ "X-CSRF-Token": token });
    if (body) headers.set("Content-Type", "application/json");
    return request<T>(path, {
      method: "POST",
      headers,
      body: body && JSON.stringify(body),
    });
  }

  try {
    return await submit();
  } catch (error) {
    if (error instanceof SessionApiError && error.code === "CSRF_INVALID") {
      return submit();
    }
    throw error;
  }
}

export const sessionApi = {
  me: (signal: AbortSignal) => request<Account>("/api/me", { signal }),
  login: (username: string, password: string) =>
    changeSession<Account>("/api/auth/login", { username, password }),
  logout: () => changeSession<void>("/api/auth/logout"),
  catalog: (signal: AbortSignal) =>
    request<Catalog>("/api/catalog", { signal }),
  assignees: (signal: AbortSignal) =>
    request<Assignees>("/api/catalog/assignees", { signal }),
};
