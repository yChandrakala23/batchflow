# BatchFlow

A fault-tolerant batch processor for LLM requests. Clients submit many prompts; workers process them within provider
limits, and every job ends as `DONE` or `DEAD` even if workers crash.

**Status: stages 1 to 4 complete.** Stage 5 is planned, not built. The AI provider is simulated.

| Stage | Scope | Done when |
|---|---|---|
| 1 | Submit API, jobs table, claiming, fake provider | 4 workers finish 1,000 jobs, one provider call each |
| 2 | Lease renewal and recovery, retries, idempotent submit | Workers are killed mid-run and no job is lost |
| 3 | Redis token limiter (reserve, then settle), pausing while the provider is down | Many workers share one limit correctly |
| 4 | Reply-length prediction | Measured against two simple methods |
| 5 | Load tests, dashboards, CI, a real provider | Results reproducible from this file |

## Run

Needs Java 17+ and Docker Desktop running.

```powershell
.\mvnw.cmd test
```

To run the app:

```powershell
docker compose up -d --wait
```

```powershell
.\mvnw.cmd spring-boot:run
```

```powershell
Invoke-RestMethod http://localhost:8080/batches -Method Post -ContentType application/json -Body '{"prompts":["hello","world"]}'
```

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
- Only tokens are limited, not requests per minute.
- PostgreSQL is a single point of failure in this setup.
