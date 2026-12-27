import { useState } from "react";
import { api, type Overview } from "./api";
import { batchName, dateTime, duration, number, plural, total } from "./format";
import { ThroughputChart } from "./ThroughputChart";
import { ProgressBar, StaleNotice } from "./ui";
import { usePolling } from "./usePolling";

const PAGE = 20;

/** The one sentence an operator needs: is anything wrong, and what? */
export function health(o: Overview): { level: "good" | "warning" | "critical"; text: string } {
  if (!o.tokens || !o.processes) return { level: "critical", text: "Redis can't be reached, so workers are paused." };
  if (o.processes.length === 0) {
    return o.pending + o.running > 0
      ? { level: "critical", text: "No workers are online, so jobs are not being processed." }
      : { level: "warning", text: "No workers are online." };
  }
  if (o.processes.every((p) => p.paused)) return { level: "critical", text: "The AI provider looks down. Calls are paused and tested regularly." };
  if (o.processes.some((p) => p.paused)) return { level: "warning", text: "Some workers can't reach the AI provider." };
  if (o.tokens.used === null) return { level: "warning", text: "Redis started empty. Calls begin once earlier usage can no longer count." };
  return { level: "good", text: o.pending + o.running > 0 ? "Processing normally." : "Ready. Nothing is waiting." };
}

export function OverviewPage({ onNew }: { onNew: () => void }) {
  const [limit, setLimit] = useState(PAGE);
  const overview = usePolling(api.overview, 3000, "overview");
  const batches = usePolling((signal) => api.batches(signal, limit), 3000, "batches");
  const o = overview.data;

  // A new limit takes effect with the next load; asking now avoids waiting for it.
  const more = () => { setLimit(limit + PAGE); batches.refresh(); };

  if (!o) {
    return overview.error && overview.error.status !== 401
      ? <StaleNotice error={overview.error} updatedAt={0} />
      : <p className="quiet" role="status">Loading…</p>;
  }
  const state = health(o);
  const used = o.tokens?.used ?? 0;
  const share = o.tokens ? Math.min(1, used / o.tokens.limit) : 0;
  const workers = o.processes?.reduce((sum, p) => sum + p.workers, 0);
  return (
    <>
      <StaleNotice error={overview.error ?? batches.error} updatedAt={overview.updatedAt} />
      <h1 className="health" data-level={state.level}><span aria-hidden="true" />{state.text}</h1>
      <dl className="figures">
        <div>
          <dt>Waiting</dt>
          <dd>{number(o.pending)}</dd>
          <dd className="quiet">{o.pending > 0 ? `Oldest for ${duration(o.waitingSeconds)}` : "Queue is empty"}</dd>
        </div>
        <div>
          <dt>Running</dt>
          <dd>{number(o.running)}</dd>
          <dd className="quiet">Claimed by a worker</dd>
        </div>
        <div>
          <dt>Token limit in use</dt>
          <dd>{o.tokens && o.tokens.used !== null ? `${Math.round((used / o.tokens.limit) * 100)}%` : "–"}</dd>
          <dd className="meter" aria-hidden="true"><span style={{ width: `${share * 100}%` }} /></dd>
          <dd className="quiet">{o.tokens ? `${number(used)} of ${number(o.tokens.limit)} per ${duration(o.tokens.windowSeconds)}` : "Unknown"}</dd>
        </div>
        <div>
          <dt>Workers online</dt>
          <dd>{workers === undefined ? "–" : number(workers)}</dd>
          <dd className="quiet">{o.processes ? `In ${plural(o.processes.length, "process", "processes")}` : "Unknown"}</dd>
        </div>
      </dl>

      <ThroughputChart minutes={o.lastHour} />

      <section aria-labelledby="batches">
        <div className="section-head"><h2 id="batches">Batches</h2></div>
        {batches.data?.length === 0 ? (
          <div className="empty">
            <p>No batches yet. Paste a list of prompts and BatchFlow sends them to the AI model for you.</p>
            <button className="primary" onClick={onNew}>New batch</button>
          </div>
        ) : (
          <table className="batches">
            <thead><tr><th>Name</th><th>Submitted</th><th>Progress</th><th className="num">Done</th><th className="num">Failed</th></tr></thead>
            <tbody>
              {batches.data?.map((b) => (
                <tr key={b.id}>
                  <td><a href={`#/batches/${b.id}`}>{batchName(b)}</a></td>
                  <td className="quiet">{dateTime(b.createdAt)}</td>
                  <td><ProgressBar batch={b} /></td>
                  <td className="num">{number(b.jobs.DONE ?? 0)} of {number(total(b))}</td>
                  <td className="num">{b.jobs.DEAD ? <strong className="bad">{number(b.jobs.DEAD)}</strong> : "0"}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
        {batches.data?.length === limit && limit < 100 && <button className="more" onClick={more}>Show older batches</button>}
      </section>
    </>
  );
}
