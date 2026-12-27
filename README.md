# BatchFlow

A fault-tolerant batch processor for LLM requests. Clients submit many prompts; workers process them within provider
limits, and every job ends as `DONE` or `DEAD` even if workers crash.

[![CI](https://github.com/yChandrakala23/batchflow/actions/workflows/ci.yml/badge.svg)](https://github.com/yChandrakala23/batchflow/actions/workflows/ci.yml)

Java 17, Spring Boot, PostgreSQL, Redis, React, TypeScript, Docker, Prometheus, Grafana. What was measured, all on one laptop:

- **No job lost or saved twice** in 3,000 jobs while worker processes were force-killed five times.
- **One token limit shared by all workers**, never exceeded in that test.
- **38% less time** for the same jobs by predicting reply lengths instead of reserving the maximum (2,048 tokens), with a
  simulated provider and real reply lengths.
- **Roughly 800 to 1,000 jobs per second** at most, and claiming stays at about 5 ms with a million finished jobs in the table.

```
Console, scripts -> API -> PostgreSQL (jobs) <-> Workers -> AI provider
                                                    |
                                               Redis (token limit)
```

## Run

Needs only Docker Desktop. Copy `.env.example` to `.env`, set the two passwords, then:

```powershell
docker compose --profile app up -d --build --wait
```

Open <http://localhost:8080> and sign in as `admin`. For more workers, add `--scale worker=3`.

![The console while a batch runs](docs/console.jpg)

The console shows whether anything is wrong, submits batches, follows their progress, shows every answer, retries failed
jobs, cancels batches and downloads results as CSV. It is built with React and TypeScript (`web/`), served by the app itself.

### API

Scripts sign in with HTTP Basic, using the same name and password:

```powershell
$auth = @{ Authorization = "Basic " + [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("admin:<password>")) }
```

```powershell
Invoke-RestMethod http://localhost:8080/batches -Method Post -Headers $auth -ContentType application/json -Body '{"name":"First","prompts":["hello","world"]}'
```

| Request | What it does |
|---|---|
| `POST /batches` | Submits prompts. With an `Idempotency-Key` header, repeating it is safe. `429` when the queue is full |
| `GET /batches?limit=20&before=<id>` | Lists batches, newest first |
| `GET /batches/{id}` | Progress and tokens used |
| `GET /batches/{id}/results?after=0&limit=100&status=DEAD` | Answers, page by page |
| `GET /batches/{id}/results.csv` | All answers as a file |
| `POST /batches/{id}/retry` | Gives failed jobs new attempts |
| `POST /batches/{id}/cancel` | Stops unfinished jobs |

### Develop

Needs Java 17+, Node 24 and Docker Desktop. Tests:

```powershell
.\mvnw.cmd test
```

```powershell
npm --prefix web ci; npm --prefix web test
```

To run it outside Docker, start `docker compose up -d --wait` and `.\mvnw.cmd spring-boot:run`, then `npm --prefix web run dev`
for a console that reloads on every change. Without `BATCHFLOW_PASSWORD`, a random password is written to the log.

### With a real model

By default the provider is simulated. Any API with OpenAI's chat completions format works; this uses
[Ollama](https://ollama.com) on the same computer, outside Docker (for Docker, see `.env.example`):

```powershell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--batchflow.provider=openai --batchflow.workers=1 --batchflow.provider-timeout=120s"
```

For another provider, set `LLM_BASE_URL`, `LLM_MODEL` and `LLM_API_KEY`, and set `token-limit` and `token-window` to your
account's limit. Only Ollama with Llama 3.1 has been tried.

### Monitoring and alerts

```powershell
docker compose --profile app --profile monitoring up -d --wait
```

Grafana is at <http://localhost:3000/d/batchflow>; sign in as `admin` with `GRAFANA_PASSWORD`. Set `ALERT_WEBHOOK_URL` to
be told when:

- no BatchFlow process answers,
- the AI provider looks down,
- jobs are waiting but none finish for five minutes, or
- a job failed for good.

![Grafana during a run with simulated failures](docs/dashboard.jpg)

### On a server

- Put a reverse proxy with HTTPS in front of port 8080 and set `HTTPS_ONLY=true`, so the session cookie is never sent
  unencrypted.
- Limit sign-in attempts in that proxy; the app itself does not.
- Keep port 8081 private. It serves health and metrics without sign-in.
- Change the PostgreSQL password in `docker-compose.yml` and back the database up.

## How claiming works

`JobQueue.claim` picks due jobs and marks them `RUNNING` in one SQL statement.

- **`FOR UPDATE`** locks the chosen rows until the statement commits, so two workers cannot take the same job.
- **`SKIP LOCKED`** makes other workers pass over those rows instead of waiting for them.
- **`fence`** goes up on every claim. `complete` only succeeds with the current value, so a slow worker whose job was
  given to someone else cannot overwrite the newer result.

## How the token limit works

Providers limit tokens per minute, but a reply's length is unknown until it arrives. So each call has three steps, shared
by all workers through two atomic Redis scripts (`src/main/resources/lua`):

1. **Reserve** what the call may use: an upper bound on the prompt's tokens plus, by default, `max-output-tokens`.
   If it does not fit, the worker keeps its job and waits.
2. **Call** the provider.
3. **Settle**: replace the reservation with the real count, which frees the rest at once.

A reservation counts from before the call starts until one window after it ends, so the limit holds whether the provider
counts tokens at the start or the end. If a worker dies, its reservation stays until the call must be over, plus one window.

When Redis starts empty, the first call waits `provider-timeout` + `token-window` (20 s by default), because earlier calls
may still count at the provider.

## Predicting reply length

Reserving the maximum is safe but wasteful: a classification reply uses 3 tokens, not 2,048. `batchflow.reservation`
selects how many output tokens to reserve:

- `maximum` (default): the most the call may use.
- `average`: the average of recent replies.
- `predicted`: a length that 95% of the last 200 replies *in the same batch* stayed under. The maximum is used until 20
  replies have been seen.

480 jobs, 32 workers, mean of 3 runs. Every method got the same jobs:

| Maximum reply | Method | Time to finish | Busiest window, % of limit | Time over the limit |
|---|---|---|---|---|
| 512 | maximum | 23.8 s | 96% | 0% |
| 512 | average | 17.6 s | 115% | 77% |
| 512 | **predicted** | **21.5 s** | **100%** | **0%** |
| 2,048 | maximum | 37.4 s | 68% | 0% |
| 2,048 | average | 18.3 s | 119% | 77% |
| 2,048 | **predicted** | **23.1 s** | **100%** | **0%** |

The average is fastest only because it breaks the limit; a real provider would reject those calls.

**How far to trust this.** Reply lengths are real: 48 replies from Llama 3.1 8B to four kinds of prompts, drawn repeatedly.
The provider is simulated and time runs 15 times faster. Each batch held one kind of prompt, which suits the method.
Unlike `maximum`, `predicted` cannot guarantee the limit: it stayed under it in these six runs. The gain grows with slower
replies and with a larger gap between the maximum and the usual length.

To repeat it (about 10 minutes; results go to `data/reservation_benchmark.csv`):

```powershell
.\mvnw.cmd test "-Dtest=ReservationBenchmark"
```

`scripts/collect_lengths.py` records the reply lengths and needs [Ollama](https://ollama.com) with `llama3.1`.

## How it scales

Median of 3 runs on one laptop that also ran PostgreSQL and Redis, in jobs per second. The token limit was set too high to
matter.

| Workers | 1 | 2 | 4 | 8 | 16 | 32 |
|---|---|---|---|---|---|---|
| Provider replies at once | 77 | 165 | 385 | 785 | 835 | 835 |

| Workers | 4 | 16 | 64 | 128 |
|---|---|---|---|---|
| Provider takes 100 ms | 32 | 129 | 503 | 936 |

With a provider that takes time, as real ones do, throughput grows with workers until it nears the ceiling of roughly 800 to
1,000 jobs per second. Raising the database connection pool from 10 to 30 did not lift that ceiling, so connections are not
the cause; what is has not been established. Single runs vary by up to about 30%.

| Finished jobs in the table | 0 | 100,000 | 1,000,000 |
|---|---|---|---|
| Median time to claim 10 jobs | 5.1 ms | 5.1 ms | 5.3 ms |

Finished jobs do not slow claiming because the index contains only pending ones. To repeat (about 5 minutes):

```powershell
.\mvnw.cmd test "-Dtest=ScalingBenchmark"
```

## How failures are handled

| What goes wrong | What happens |
|---|---|
| A worker crashes | Its leases stop being renewed; any other worker returns the jobs to the queue |
| A call takes longer than the lease | The lease is renewed every third of its length, so the job stays with its worker |
| A call hangs | It is stopped after `provider-timeout` and counts as a failure |
| The provider returns a temporary error | Retried after 1 s, 2 s, 4 s... with random variation, up to `max-attempts`, then `DEAD` |
| The provider is down | After 10 failures in a row, calls pause; one test call every 15 s checks whether it is back. Failures during a pause do not use up a job's attempts |
| Redis is down | Workers pause, because the shared usage is unknown |
| The request is invalid | `DEAD` at once, with the reason in `last_error` |
| A job crashes every worker | Each crash counts as a failure, so it ends up `DEAD` |
| The app is stopped normally | Calls in progress finish; claimed jobs not yet started are handed back |
| More than `max-queued-jobs` are waiting | New batches are refused with `429` until the queue is shorter |
| A batch is cancelled during a call | The reply is discarded; the tokens it used still count |
| A client sends the same batch twice | With an `Idempotency-Key` header, the original batch is returned |

To force-kill real worker processes during a run, then check the results and the shared limit:

```powershell
.\mvnw.cmd package
```

```powershell
python scripts\crash_test.py
```

## Known limits

- **At-least-once calls.** A crash after the provider replies but before the result is saved means the prompt is sent
  again. Only one result is ever stored.
- **A crash counts against every job the worker had claimed** (up to `claim-size`), including ones it had not started.
- **The limit assumes** `reservation: maximum`, that `maxInputTokens` really is an upper bound, that the provider obeys `max-output-tokens`, and that
  nothing else uses the same provider account.
- **Large prompts can wait longer** than small ones when the limit is nearly reached, because small ones fit first.
- **Each process detects an outage separately**, and if the only job left always fails with a temporary error during a
  pause, it waits rather than becoming `DEAD`.
- **Predictions are kept in memory per process**, so each one learns again after a restart. The first replies to finish tend to
  be the shortest, so early predictions can be too low.
- There is one account, and everyone who signs in sees every batch. Sessions are kept in memory, so restarting the app signs
  everyone out, and only one `app` container can serve the console; `worker` containers scale freely.
- Jobs run roughly in the order they were submitted, so a large batch delays the ones after it.
- Finished batches are kept forever; nothing deletes old ones.
- After Redis starts empty, the first wait includes the whole `provider-timeout`: over two minutes with the Ollama settings above.
- Only tokens are limited, not requests per minute.
- PostgreSQL is a single point of failure in this setup.
