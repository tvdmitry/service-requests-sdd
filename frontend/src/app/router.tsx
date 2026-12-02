import { createBrowserRouter } from "react-router";
import { RecoveryScreen } from "./AppErrorBoundary";
import { CreateRequestPage } from "../pages/requests/CreateRequestPage";
import {
  RequestDetailPage,
  RequestListPage,
} from "../pages/requests/RequestPages";
import { SessionPanel } from "../pages/session/SessionPanel";
import { StatusPage } from "../pages/status/StatusPage";

export const router = createBrowserRouter([
  {
    path: "/",
    element: (
      <StatusPage>
        <SessionPanel />
      </StatusPage>
    ),
    ErrorBoundary: RecoveryScreen,
    children: [
      { path: "requests", element: <RequestListPage /> },
      { path: "requests/new", element: <CreateRequestPage /> },
      { path: "requests/:id", element: <RequestDetailPage /> },
    ],
  },
]);
