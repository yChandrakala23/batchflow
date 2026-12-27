export const STATUSES = ["PENDING", "RUNNING", "DONE", "DEAD", "CANCELLED"] as const;
export type Status = (typeof STATUSES)[number];

export const STATUS_NAMES: Record<Status, string> = {
  PENDING: "Waiting",
  RUNNING: "Running",
  DONE: "Done",
  DEAD: "Failed",
  CANCELLED: "Cancelled",
};

export interface Batch {
  id: string;
  name: string | null;
  createdAt: string;
  jobs: Partial<Record<Status, number>>;
  /** Null in lists. */
  inputTokens: number | null;
  outputTokens: number | null;
}

export interface Job {
  id: number;
  prompt: string;
  status: Status;
  result: string | null;
  lastError: string | null;
  failures: number;
  finishedAt: string | null;
}

export interface Minute {
  start: string;
  done: number;
  failed: number;
}

export interface Overview {
  pending: number;
  running: number;
  waitingSeconds: number;
  lastHour: Minute[];
  tokens: { used: number | null; limit: number; windowSeconds: number } | null;
  processes: { id: string; workers: number; jobsHeld: number; paused: boolean }[] | null;
}

export class ApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
  }
}

/** Sent on window when the server says that the session has ended. */
export const SIGNED_OUT = "batchflow:signed-out";

function csrfToken(): string {
  return decodeURIComponent(document.cookie.match(/(?:^|; )XSRF-TOKEN=([^;]*)/)?.[1] ?? "");
}

async function call<T>(path: string, init: RequestInit = {}): Promise<T> {
  let response: Response;
  try {
    response = await fetch(path, {
      ...init,
      headers: { ...init.headers, ...(init.method === "POST" ? { "X-XSRF-TOKEN": csrfToken() } : {}) },
    });
  } catch (error) {
    if (init.signal?.aborted) throw error;
    throw new ApiError(0, "Can't reach the server.");
  }
  if (response.status === 401 && path !== "/login") window.dispatchEvent(new Event(SIGNED_OUT));
  if (!response.ok) {
    const problem = await response.json().catch(() => null);
    throw new ApiError(response.status, problem?.detail ?? `The server answered with an error (${response.status}).`);
  }
  return (response.status === 204 ? undefined : await response.json()) as T;
}

const post = <T>(path: string, body?: BodyInit, headers: Record<string, string> = {}) =>
  call<T>(path, { method: "POST", body, headers });

export const api = {
  session: () => call<{ user: string }>("/session"),
  signIn: (username: string, password: string) => post<void>("/login", new URLSearchParams({ username, password })),
  signOut: () => post<void>("/logout"),
  overview: (signal: AbortSignal) => call<Overview>("/overview", { signal }),
  batches: (signal: AbortSignal, limit: number) => call<Batch[]>(`/batches?limit=${limit}`, { signal }),
  batch: (id: string, signal: AbortSignal) => call<Batch>(`/batches/${id}`, { signal }),
  jobs: (id: string, status: Status | null, limit: number, signal: AbortSignal) =>
    call<Job[]>(`/batches/${id}/results?limit=${limit}${status ? `&status=${status}` : ""}`, { signal }),
  /** The same key always gives the same batch, so pressing the button again after a lost reply is safe. */
  submit: (name: string, prompts: string[], key: string) =>
    post<Batch>("/batches", JSON.stringify({ name, prompts }), { "Content-Type": "application/json", "Idempotency-Key": key }),
  retry: (id: string) => post<{ jobs: number }>(`/batches/${id}/retry`),
  cancel: (id: string) => post<{ jobs: number }>(`/batches/${id}/cancel`),
  csvUrl: (id: string) => `/batches/${id}/results.csv`,
};
