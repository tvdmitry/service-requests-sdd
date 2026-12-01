import { Component, type ReactNode } from "react";

export function RecoveryScreen() {
  return (
    <main>
      <h1>Не удалось открыть приложение</h1>
      <button onClick={() => window.location.reload()}>
        Перезагрузить страницу
      </button>
    </main>
  );
}

export class AppErrorBoundary extends Component<
  { children: ReactNode },
  { failed: boolean }
> {
  state = { failed: false };

  static getDerivedStateFromError() {
    return { failed: true };
  }

  render() {
    return this.state.failed ? <RecoveryScreen /> : this.props.children;
  }
}
