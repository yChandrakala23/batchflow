import { useEffect, useId, useRef, type ReactNode } from "react";
import { STATUS_NAMES, STATUSES, type ApiError, type Batch, type Status } from "./api";
import { number, time, total } from "./format";

const ICONS: Record<Status, ReactNode> = {
  PENDING: <circle cx="8" cy="8" r="5.5" fill="none" stroke="currentColor" strokeWidth="1.5" />,
  RUNNING: <path d="M8 2.5a5.5 5.5 0 1 1-5.5 5.5" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />,
  DONE: <path d="m3 8.5 3.2 3.2L13 4.9" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" />,
  DEAD: <path d="m4 4 8 8m0-8-8 8" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />,
  CANCELLED: <path d="M3.5 8h9" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />,
};

export function StatusLabel({ status }: { status: Status }) {
  return (
    <span className="status" data-status={status}>
      <svg viewBox="0 0 16 16" width="14" height="14" aria-hidden="true">{ICONS[status]}</svg>
      {STATUS_NAMES[status]}
    </span>
  );
}

/** Waiting jobs are the empty track, so the bar fills as work finishes. */
export function ProgressBar({ batch, large = false }: { batch: Batch; large?: boolean }) {
  const all = total(batch);
  const summary = STATUSES.filter((s) => batch.jobs[s]).map((s) => `${number(batch.jobs[s] ?? 0)} ${STATUS_NAMES[s].toLowerCase()}`).join(", ");
  return (
    <div className={large ? "progress large" : "progress"} role="img" aria-label={summary} title={summary}>
      {(["DONE", "DEAD", "CANCELLED", "RUNNING"] as const).map((s) => {
        const share = (batch.jobs[s] ?? 0) / all;
        return share > 0 && <span key={s} data-status={s} style={{ flexGrow: share }} />;
      })}
      {(batch.jobs.PENDING ?? 0) > 0 && <span style={{ flexGrow: (batch.jobs.PENDING ?? 0) / all }} />}
    </div>
  );
}

/** Shown above data that could not be refreshed. */
export function StaleNotice({ error, updatedAt }: { error: ApiError | null; updatedAt: number }) {
  if (!error || error.status === 401) return null;
  return (
    <p className="notice" role="status">
      <strong>{error.message}</strong> {updatedAt > 0 && `Showing data from ${time(new Date(updatedAt).toISOString())}. `}Trying again automatically.
    </p>
  );
}

export function Dialog({ title, onClose, children }: { title: string; onClose: () => void; children: ReactNode }) {
  const ref = useRef<HTMLDialogElement>(null);
  const heading = useId();
  useEffect(() => {
    const dialog = ref.current;
    if (dialog && !dialog.open) dialog.showModal();
    return () => dialog?.close();
  }, []);
  return (
    <dialog ref={ref} aria-labelledby={heading} onCancel={(event) => { event.preventDefault(); onClose(); }}>
      <h2 id={heading}>{title}</h2>
      {children}
    </dialog>
  );
}
