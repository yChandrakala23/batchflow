import { useState } from "react";
import { api, ApiError, STATUS_NAMES, STATUSES, type Job, type Status } from "./api";
import { batchName, dateTime, number, plural, total, unfinished } from "./format";
import { Dialog, ProgressBar, StaleNotice, StatusLabel } from "./ui";
import { usePolling } from "./usePolling";

const PAGE = 50;
const MOST = 1000;

function JobRow({ job }: { job: Job }) {
  const answer = job.result ?? (job.status === "DEAD" || (job.status === "PENDING" && job.lastError) ? job.lastError : null);
  return (
    <tr>
      <td><StatusLabel status={job.status} />{job.failures > 0 && job.status !== "DEAD" && <span className="quiet small">{plural(job.failures, "failed try", "failed tries")}</span>}</td>
      <td colSpan={2}>
        <details>
          <summary><span className="clip">{job.prompt}</span><span className={job.result === null ? "clip quiet" : "clip"}>{answer ?? "–"}</span></summary>
          <h3>Prompt</h3><pre>{job.prompt}</pre>
          <h3>{job.result === null ? "Last error" : "Answer"}</h3><pre>{answer ?? "None"}</pre>
        </details>
      </td>
    </tr>
  );
}

export function BatchPage({ id }: { id: string }) {
  const [filter, setFilter] = useState<Status | null>(null);
  const [limit, setLimit] = useState(PAGE);
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<{ text: string; bad: boolean } | null>(null);
  const [active, setActive] = useState(true);
  const batch = usePolling(async (signal) => {
    const loaded = await api.batch(id, signal);
    setActive(unfinished(loaded) > 0);
    return loaded;
  }, active ? 2000 : 15000, id);
  const jobs = usePolling((signal) => api.jobs(id, filter, limit, signal), active ? 2000 : null, `${id} ${filter} ${limit} ${active}`);
  // Keeps the previous rows on screen while a different filter or length loads.
  const [rows, setRows] = useState<Job[] | null>(null);
  if (jobs.data && jobs.data !== rows) setRows(jobs.data);

  if (batch.error?.status === 404 || batch.error?.status === 400) {
    return <div className="empty"><h1>This batch doesn't exist</h1><p>The link may be wrong.</p><a href="#/">Back to overview</a></div>;
  }
  const b = batch.data;
  if (!b) return batch.error ? <StaleNotice error={batch.error} updatedAt={0} /> : <p className="quiet" role="status">Loading…</p>;

  const act = async (action: () => Promise<{ jobs: number }>, done: (n: number) => string) => {
    setBusy(true);
    try {
      setMessage({ text: done((await action()).jobs), bad: false });
      setActive(true);
      batch.refresh();
      jobs.refresh();
    } catch (error) {
      setMessage({ text: error instanceof ApiError ? error.message : "Something went wrong.", bad: true });
    } finally {
      setBusy(false);
      setConfirming(false);
    }
  };
  const all = total(b);
  const finished = (b.jobs.DONE ?? 0) + (b.jobs.DEAD ?? 0);
  return (
    <>
      <StaleNotice error={batch.error ?? jobs.error} updatedAt={batch.updatedAt} />
      <a className="back" href="#/">Overview</a>
      <div className="title">
        <div>
          <h1>{batchName(b)}</h1>
          <p className="quiet">Submitted {dateTime(b.createdAt).replace("Today", "today")} · {number((b.inputTokens ?? 0) + (b.outputTokens ?? 0))} tokens used</p>
        </div>
        <div className="actions">
          {(b.jobs.DEAD ?? 0) > 0 && <button disabled={busy} onClick={() => act(() => api.retry(id), (n) => `${plural(n, "job")} back in the queue.`)}>Retry failed jobs</button>}
          {unfinished(b) > 0 && <button disabled={busy} onClick={() => setConfirming(true)}>Cancel batch</button>}
          <a className="button" href={api.csvUrl(id)} download>Download CSV</a>
        </div>
      </div>
      {message && <p className="notice" data-bad={message.bad || undefined} role="status">{message.text}</p>}
      <p className="finished"><strong>{number(finished)}</strong> of {number(all)} finished</p>
      <ProgressBar batch={b} large />

      <div className="filters" role="group" aria-label="Show jobs">
        <button aria-pressed={filter === null} onClick={() => { setFilter(null); setLimit(PAGE); }}>All <span>{number(all)}</span></button>
        {STATUSES.filter((s) => b.jobs[s] || s === filter).map((s) => (
          <button key={s} aria-pressed={filter === s} data-status={s} onClick={() => { setFilter(s); setLimit(PAGE); }}>{STATUS_NAMES[s]} <span>{number(b.jobs[s] ?? 0)}</span></button>
        ))}
      </div>
      <table className="jobs" aria-busy={!jobs.data}>
        <thead><tr><th>Status</th><th>Prompt</th><th>Answer</th></tr></thead>
        <tbody>{rows?.map((job) => <JobRow key={job.id} job={job} />)}</tbody>
      </table>
      {rows?.length === 0 && <p className="quiet empty-row">No jobs with this status.</p>}
      {rows && rows.length >= limit && (limit < MOST
        ? <button className="more" onClick={() => setLimit(Math.min(MOST, limit === PAGE ? 200 : limit * 5))}>Show more</button>
        : <p className="quiet">Showing the first {number(MOST)}. Download the CSV for all of them.</p>)}

      {confirming && (
        <Dialog title="Cancel this batch?" onClose={() => setConfirming(false)}>
          <p>{plural(unfinished(b), "unfinished job")} will stop. This can't be undone. Finished answers are kept.</p>
          <div className="dialog-actions">
            <button onClick={() => setConfirming(false)}>Keep running</button>
            <button className="danger" disabled={busy} onClick={() => act(() => api.cancel(id), (n) => `${plural(n, "job")} cancelled.`)}>Cancel batch</button>
          </div>
        </Dialog>
      )}
    </>
  );
}
