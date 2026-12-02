export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly fieldErrors: Record<string, string>,
  ) {
    super(message);
  }
}

export function errorMessage(error: unknown) {
  return error instanceof ApiError
    ? error.message
    : "Не удалось связаться с сервером. Попробуйте ещё раз.";
}

export async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(path, {
    credentials: "same-origin",
    cache: "no-store",
    ...init,
  });
  if (response.status === 204) return undefined as T;
  const body: unknown = await response.json().catch(() => undefined);
  if (!response.ok) {
    const error = body && typeof body === "object" ? body : {};
    const fields = "fieldErrors" in error ? error.fieldErrors : undefined;
    throw new ApiError(
      response.status,
      "code" in error && typeof error.code === "string" ? error.code : "",
      "message" in error && typeof error.message === "string"
        ? error.message
        : "Сервер не смог обработать запрос.",
      fields && typeof fields === "object"
        ? Object.fromEntries(
            Object.entries(fields).filter(
              (entry): entry is [string, string] =>
                typeof entry[1] === "string",
            ),
          )
        : {},
    );
  }
  if (body === undefined) throw new Error("Сервер вернул нечитаемый ответ.");
  return body as T;
}

export async function postWithCsrf<T>(
  path: string,
  body?: object,
  init?: Pick<RequestInit, "headers" | "signal">,
): Promise<T> {
  async function submit() {
    const { token } = await request<{ token: string }>("/api/auth/csrf", {
      signal: init?.signal,
    });
    const headers = new Headers(init?.headers);
    headers.set("X-CSRF-Token", token);
    if (body) headers.set("Content-Type", "application/json");
    return request<T>(path, {
      method: "POST",
      headers,
      body: body && JSON.stringify(body),
      signal: init?.signal,
    });
  }

  try {
    return await submit();
  } catch (error) {
    if (error instanceof ApiError && error.code === "CSRF_INVALID") {
      return submit();
    }
    throw error;
  }
}
