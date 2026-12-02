import { postWithCsrf, request } from "./http";

export type Role = "REQUESTER" | "EXECUTOR" | "SERVICE_MANAGER" | "ORG_MANAGER";

export const roleNames: Record<Role, string> = {
  REQUESTER: "Заявитель",
  EXECUTOR: "Исполнитель",
  SERVICE_MANAGER: "Руководитель службы",
  ORG_MANAGER: "Руководитель организации",
};

export type Account = { id: string; displayName: string; role: Role };
export type Catalog = {
  projects: { id: string; name: string }[];
  services: { code: string; name: string }[];
};
export type Assignees = { assignees: { id: string; displayName: string }[] };

export const sessionApi = {
  me: (signal: AbortSignal) => request<Account>("/api/me", { signal }),
  login: (username: string, password: string) =>
    postWithCsrf<Account>("/api/auth/login", { username, password }),
  logout: () => postWithCsrf<void>("/api/auth/logout"),
  catalog: (signal: AbortSignal) =>
    request<Catalog>("/api/catalog", { signal }),
  assignees: (signal: AbortSignal) =>
    request<Assignees>("/api/catalog/assignees", { signal }),
};
