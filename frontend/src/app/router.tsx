import { createBrowserRouter } from "react-router";
import { RecoveryScreen } from "./AppErrorBoundary";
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
  },
]);
