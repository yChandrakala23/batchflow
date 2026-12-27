import type { Batch } from "./api";

export const number = (n: number) => n.toLocaleString("en");

export function duration(seconds: number): string {
  if (seconds < 60) return `${Math.round(seconds)} s`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)} min`;
  return `${Math.floor(seconds / 3600)} h ${Math.floor((seconds % 3600) / 60)} min`;
}

export const plural = (n: number, one: string, many = `${one}s`) => `${number(n)} ${n === 1 ? one : many}`;

export const time = (iso: string) => new Date(iso).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });

export function dateTime(iso: string): string {
  const date = new Date(iso);
  const today = date.toDateString() === new Date().toDateString();
  return today ? `Today, ${time(iso)}` : `${date.toLocaleDateString([], { day: "numeric", month: "short", year: "numeric" })}, ${time(iso)}`;
}

export const batchName = (batch: Batch) => batch.name ?? `Batch ${batch.id.slice(0, 8)}`;

export const total = (batch: Batch) => Object.values(batch.jobs).reduce((sum, n) => sum + n, 0);

export const unfinished = (batch: Batch) => (batch.jobs.PENDING ?? 0) + (batch.jobs.RUNNING ?? 0);

/** One prompt per line; empty lines are ignored. */
export const parsePrompts = (text: string) => text.split(/\r?\n/).map((line) => line.trim()).filter(Boolean);

/** Three to five round values from 0 up to at least {@code max}. */
export function ticks(max: number): number[] {
  const rough = Math.max(max, 4) / 4;
  const power = 10 ** Math.floor(Math.log10(rough));
  const step = [1, 2, 5, 10].map((n) => n * power).find((n) => n >= rough) ?? rough;
  return Array.from({ length: Math.ceil(Math.max(max, 1) / step) + 1 }, (_, i) => i * step);
}
