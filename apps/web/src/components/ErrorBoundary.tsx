import { AlertTriangle } from "lucide-react";
import { Component, type ErrorInfo, type ReactNode } from "react";
import { Button } from "./ui/button";

type Props = { children: ReactNode; resetKey?: unknown };
type State = { error: Error | null; resetKey?: unknown };

/** A crash in one screen shows a readable message instead of a blank page. */
export class ErrorBoundary extends Component<Props, State> {
  state: State = { error: null, resetKey: this.props.resetKey };

  static getDerivedStateFromError(error: Error): Partial<State> {
    return { error };
  }

  // navigating elsewhere gives the next screen a fresh start
  static getDerivedStateFromProps(props: Props, state: State): Partial<State> | null {
    return props.resetKey !== state.resetKey ? { error: null, resetKey: props.resetKey } : null;
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error("TeamBrain screen failed", error, info.componentStack);
  }

  render() {
    if (!this.state.error) return this.props.children;
    // a lazy screen that can't be fetched (usually a new version was deployed) gets a reload hint
    const chunk = /dynamically imported module|Loading chunk|Importing a module script failed/i.test(this.state.error.message);
    return (
      <div role="alert" className="flex flex-col items-center gap-3 px-6 py-16 text-center">
        <AlertTriangle className="size-8 text-warn" aria-hidden />
        <h2 className="text-base font-semibold">This page couldn't be shown</h2>
        <p className="max-w-md text-sm text-muted">
          {chunk
            ? "TeamBrain was updated or the connection dropped while this page was loading. Reload to get the latest version."
            : "Something went wrong while showing this page. Reload to try again; if it keeps happening, tell your TeamBrain admin."}
        </p>
        <Button size="sm" variant="primary" onClick={() => window.location.reload()}>
          Reload
        </Button>
      </div>
    );
  }
}
