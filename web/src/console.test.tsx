import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { beforeEach, expect, test, vi } from "vitest";
import { App } from "./App";
import type { Overview } from "./api";
import { parsePrompts, ticks } from "./format";
import { health } from "./OverviewPage";

const ID = "11111111-2222-3333-4444-555555555555";
const overview: Overview = {
  pending: 0, running: 0, waitingSeconds: 0, lastHour: [{ start: "2026-01-01T10:00:00Z", done: 5, failed: 1 }],
  tokens: { used: 100, limit: 1000, windowSeconds: 10 }, processes: [{ id: "a", workers: 4, jobsHeld: 0, paused: false }],
};
const batch = { id: ID, name: "Reviews", createdAt: "2026-01-01T10:00:00Z", jobs: { DONE: 3, DEAD: 1, PENDING: 2 }, inputTokens: 10, outputTokens: 5 };

type Reply = [number, unknown?] | (() => Promise<never>);
let replies: Record<string, Reply>;
let calls: { path: string; init: RequestInit }[];

beforeEach(() => {
  location.hash = "";
  document.cookie = "XSRF-TOKEN=token";
  calls = [];
  replies = { "/session": [200, { user: "admin" }], "/overview": [200, overview], "/batches?limit=20": [200, [batch]] };
  vi.stubGlobal("fetch", async (path: string, init: RequestInit = {}) => {
    calls.push({ path, init });
    const reply = replies[path] ?? [404, {}];
    if (typeof reply === "function") return reply();
    return new Response(reply[0] === 204 ? null : JSON.stringify(reply[1] ?? {}), { status: reply[0] });
  });
});

test("prompts are one per line, without empty lines", () => {
  expect(parsePrompts(" a \r\n\n  \nb")).toEqual(["a", "b"]);
});

test("the axis reaches the largest value in round steps", () => {
  expect(ticks(0)).toEqual([0, 1]);
  expect(ticks(7)).toEqual([0, 2, 4, 6, 8]);
  expect(ticks(23456).at(-1)).toBe(30000);
});

test.each([
  ["good", {}],
  ["critical", { tokens: null, processes: null }],
  ["critical", { processes: [], pending: 5 }],
  ["warning", { processes: [] }],
  ["critical", { processes: [{ id: "a", workers: 4, jobsHeld: 0, paused: true }] }],
  ["warning", { tokens: { used: null, limit: 1, windowSeconds: 1 } }],
] as const)("health is %s for %j", (level, change) => {
  expect(health({ ...overview, ...change } as Overview).level).toBe(level);
});

test("signing in shows the overview, a wrong password shows why not", async () => {
  replies["/session"] = [401];
  replies["/login"] = [401];
  render(<App />);
  fireEvent.change(await screen.findByLabelText("Name"), { target: { value: "admin" } });
  fireEvent.change(screen.getByLabelText("Password"), { target: { value: "x" } });
  fireEvent.click(screen.getByRole("button", { name: "Sign in" }));
  expect((await screen.findByRole("alert")).textContent).toContain("wrong");

  replies["/login"] = [204];
  replies["/session"] = [200, { user: "admin" }];
  fireEvent.click(screen.getByRole("button", { name: "Sign in" }));
  expect(await screen.findByText("Reviews")).toBeTruthy();
});

test("an ended session leads back to signing in", async () => {
  replies["/overview"] = [401];
  render(<App />);
  expect(await screen.findByLabelText("Password")).toBeTruthy();
});

test("sending a batch again after a lost reply uses the same key", async () => {
  replies["/batches"] = () => Promise.reject(new TypeError("network"));
  render(<App />);
  fireEvent.click(await screen.findByRole("button", { name: "New batch" }));
  const dialog = within(screen.getByRole("dialog"));
  fireEvent.click(dialog.getByRole("button", { name: "Submit batch" }));
  expect(dialog.getByRole("alert").textContent).toContain("at least one");
  fireEvent.change(dialog.getByLabelText(/Prompts/), { target: { value: "a\nb" } });
  fireEvent.click(dialog.getByRole("button", { name: "Submit batch" }));
  expect((await dialog.findByRole("alert")).textContent).toContain("reach the server");

  replies["/batches"] = [202, batch];
  fireEvent.click(dialog.getByRole("button", { name: "Submit batch" }));
  await waitFor(() => expect(location.hash).toBe(`#/batches/${ID}`));
  const keys = calls.filter((c) => c.path === "/batches").map((c) => new Headers(c.init.headers).get("Idempotency-Key"));
  expect(keys).toHaveLength(2);
  expect(keys[0]).toBe(keys[1]);
});

test("cancelling a batch asks first", async () => {
  location.hash = `#/batches/${ID}`;
  replies[`/batches/${ID}`] = [200, batch];
  replies[`/batches/${ID}/results?limit=50`] = [200, [{ id: 1, prompt: "<b>hi</b>", status: "DEAD", result: null, lastError: "400", failures: 5, finishedAt: null }]];
  replies[`/batches/${ID}/cancel`] = [200, { jobs: 2 }];
  render(<App />);
  expect((await screen.findAllByText("<b>hi</b>")).length).toBeGreaterThan(0);
  fireEvent.click(screen.getByRole("button", { name: "Cancel batch" }));
  expect(calls.some((c) => c.path.endsWith("/cancel"))).toBe(false);
  fireEvent.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Cancel batch" }));
  expect(await screen.findByText("2 jobs cancelled.")).toBeTruthy();
  const sent = calls.find((c) => c.path.endsWith("/cancel"));
  expect(new Headers(sent?.init.headers).get("X-XSRF-TOKEN")).toBe("token");
});

test("old data stays visible while the server cannot be reached", async () => {
  render(<App />);
  await screen.findByText("Reviews");
  replies["/overview"] = () => Promise.reject(new TypeError("network"));
  expect(await screen.findByText("Can't reach the server.", {}, { timeout: 5000 })).toBeTruthy();
  expect(screen.getByText("Reviews")).toBeTruthy();
}, 10000);
