import { useEffect, useRef, useState, type KeyboardEvent, type PointerEvent } from "react";
import type { Minute } from "./api";
import { number, ticks, time } from "./format";

const HEIGHT = 200;
const TOP = 8;
const BOTTOM = 24;
const LEFT = 44;
const GAP = 2;
const TOOLTIP = 132; // its width in styles.css

/** Rounded at the top only, because the bottom stands on the axis or on another bar. */
function column(x: number, y: number, width: number, height: number): string {
  const r = Math.min(4, width / 2, height);
  return `M${x},${y + height}V${y + r}Q${x},${y} ${x + r},${y}H${x + width - r}Q${x + width},${y} ${x + width},${y + r}V${y + height}Z`;
}

export function ThroughputChart({ minutes }: { minutes: Minute[] }) {
  const box = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState(800);
  const [active, setActive] = useState<number | null>(null);
  const [table, setTable] = useState(false);

  useEffect(() => {
    if (!box.current || typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(([entry]) => { if (entry && entry.contentRect.width > 0) setWidth(entry.contentRect.width); });
    observer.observe(box.current);
    return () => observer.disconnect();
  }, [table]);

  const done = minutes.reduce((sum, m) => sum + m.done, 0);
  const failed = minutes.reduce((sum, m) => sum + m.failed, 0);
  const scale = ticks(Math.max(...minutes.map((m) => m.done + m.failed)));
  const top = scale.at(-1) ?? 1;
  const plot = HEIGHT - TOP - BOTTOM;
  const band = (width - LEFT) / minutes.length;
  const bar = Math.min(24, Math.max(1, band - GAP));
  const height = (jobs: number) => (jobs === 0 ? 0 : Math.max(2, (jobs / top) * plot));
  const base = TOP + plot;
  const shown = active === null ? undefined : minutes[active];

  const onMove = (event: PointerEvent<SVGSVGElement>) => {
    const i = Math.floor((event.clientX - event.currentTarget.getBoundingClientRect().left - LEFT) / band);
    setActive(i >= 0 && i < minutes.length ? i : null);
  };
  const onKey = (event: KeyboardEvent) => {
    const step = event.key === "ArrowLeft" ? -1 : event.key === "ArrowRight" ? 1 : 0;
    if (step === 0) return;
    event.preventDefault();
    setActive((i) => Math.min(minutes.length - 1, Math.max(0, (i ?? minutes.length - 1) + step)));
  };

  return (
    <section aria-labelledby="throughput">
      <div className="section-head">
        <div>
          <h2 id="throughput">Finished jobs per minute</h2>
          <p className="quiet">Last hour: {number(done)} done, {number(failed)} failed</p>
        </div>
        <button className="plain" onClick={() => setTable(!table)} aria-pressed={table}>{table ? "Show chart" : "Show table"}</button>
      </div>
      {table ? (
        <div className="scroll">
          <table>
            <thead><tr><th>Minute</th><th className="num">Done</th><th className="num">Failed</th></tr></thead>
            <tbody>
              {minutes.toReversed().map((m) => (
                <tr key={m.start}><td>{time(m.start)}</td><td className="num">{number(m.done)}</td><td className="num">{number(m.failed)}</td></tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : (
        <div className="chart" ref={box}>
          <ul className="legend"><li data-status="DONE">Done</li><li data-status="DEAD">Failed</li></ul>
          <svg width={width} height={HEIGHT} role="img" tabIndex={0}
            aria-label={`Finished jobs per minute in the last hour. ${number(done)} done, ${number(failed)} failed. Use the arrow keys to read single minutes.`}
            onPointerMove={onMove} onPointerLeave={() => setActive(null)} onKeyDown={onKey} onBlur={() => setActive(null)}>
            {scale.map((value) => (
              <g key={value}>
                <line className="grid" x1={LEFT} x2={width} y1={base - (value / top) * plot} y2={base - (value / top) * plot} />
                <text x={LEFT - 8} y={base - (value / top) * plot + 4} textAnchor="end">{top >= 10000 ? `${value / 1000}K` : number(value)}</text>
              </g>
            ))}
            {active !== null && <rect className="hover" x={LEFT + active * band} y={TOP} width={band} height={plot} />}
            {minutes.map((m, i) => {
              const x = LEFT + i * band + (band - bar) / 2;
              const doneHeight = height(m.done);
              const gap = m.done > 0 && m.failed > 0 ? GAP : 0;
              return (
                <g key={m.start}>
                  {m.done > 0 && (m.failed > 0
                    ? <rect data-status="DONE" x={x} y={base - doneHeight} width={bar} height={doneHeight} />
                    : <path data-status="DONE" d={column(x, base - doneHeight, bar, doneHeight)} />)}
                  {m.failed > 0 && <path data-status="DEAD" d={column(x, base - doneHeight - gap - height(m.failed), bar, height(m.failed))} />}
                  {i % 15 === 0 && (minutes.length - i) * band > 110 && <text x={LEFT + i * band} y={HEIGHT - 6}>{time(m.start)}</text>}
                </g>
              );
            })}
            {minutes.length > 0 && <text x={width} y={HEIGHT - 6} textAnchor="end">Now</text>}
          </svg>
          {shown && active !== null && (
            <div className="tooltip" role="status" style={{ left: LEFT + (active < minutes.length / 2 ? (active + 1) * band + 8 : active * band - TOOLTIP - 8) }}>
              <span>{time(shown.start)}</span>
              <span data-status="DONE"><strong>{number(shown.done)}</strong> done</span>
              <span data-status="DEAD"><strong>{number(shown.failed)}</strong> failed</span>
            </div>
          )}
          {done + failed === 0 && <p className="chart-empty">No jobs finished in the last hour.</p>}
        </div>
      )}
    </section>
  );
}
