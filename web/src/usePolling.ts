import { useCallback, useEffect, useRef, useState } from "react";
import { ApiError } from "./api";

export interface Polled<T> {
  data: T | null;
  error: ApiError | null;
  /** When the shown data arrived. */
  updatedAt: number;
  refresh: () => void;
}

/**
 * Loads now and again {@code everyMs} after each reply; null stops repeating. Old data stays visible when a load
 * fails. Nothing is loaded while the tab is hidden.
 */
export function usePolling<T>(load: (signal: AbortSignal) => Promise<T>, everyMs: number | null, key: string): Polled<T> {
  const [state, setState] = useState<{ key: string; data: T | null; error: ApiError | null; updatedAt: number }>({
    key, data: null, error: null, updatedAt: 0,
  });
  const [round, setRound] = useState(0);
  const latest = useRef(load);
  latest.current = load;
  const refresh = useCallback(() => setRound((n) => n + 1), []);

  useEffect(() => {
    const abort = new AbortController();
    let timer: number | undefined;
    const run = async () => {
      window.clearTimeout(timer);
      if (document.hidden) return; // continues on visibilitychange
      try {
        const data = await latest.current(abort.signal);
        if (abort.signal.aborted) return;
        setState({ key, data, error: null, updatedAt: Date.now() });
      } catch (error) {
        if (abort.signal.aborted) return;
        const problem = error instanceof ApiError ? error : new ApiError(0, "Something went wrong in the console.");
        setState((old) => ({ key, data: old.key === key ? old.data : null, error: problem, updatedAt: old.updatedAt }));
      }
      if (everyMs !== null) timer = window.setTimeout(run, everyMs);
    };
    const onVisible = () => { if (!document.hidden && everyMs !== null) void run(); };
    void run();
    document.addEventListener("visibilitychange", onVisible);
    return () => {
      abort.abort();
      window.clearTimeout(timer);
      document.removeEventListener("visibilitychange", onVisible);
    };
  }, [key, everyMs, round]);

  return state.key === key ? { ...state, refresh } : { data: null, error: null, updatedAt: 0, refresh };
}
