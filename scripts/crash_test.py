"""Force-kills real worker processes that share one token limit. Then checks that no job was lost or saved twice,
and that all processes together stayed under the limit.

Needs Docker Desktop, and the jar: .\\mvnw.cmd package -DskipTests
Uses its own PostgreSQL database (batchflow_crash) and Redis database (1), both emptied on every run.
"""
import base64, datetime, json, os, pathlib, random, re, secrets, subprocess, sys, time, urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
JOBS, WORKERS, KILLS, SEED = 3000, 3, 5, 7
LIMIT, WINDOW = 80_000, 10  # tokens, seconds
DB = "batchflow_crash"
JAVA = str(pathlib.Path(os.environ["JAVA_HOME"], "bin", "java")) if "JAVA_HOME" in os.environ else "java"
LOGS = ROOT / "target" / "crash-test"
PASSWORD = secrets.token_hex(16)
SIGN_IN = {"Authorization": "Basic " + base64.b64encode(f"admin:{PASSWORD}".encode()).decode()}


def sql(query, db=DB):
    out = subprocess.run(["docker", "compose", "exec", "-T", "postgres", "psql", "-U", "batchflow", "-d", db,
                          "-v", "ON_ERROR_STOP=1", "-qAt", "-c", query], cwd=ROOT, capture_output=True, text=True)
    if out.returncode:
        sys.exit(f"psql failed: {out.stderr}")
    return out.stdout.strip()


def start(name, port, workers):
    log = open(LOGS / f"{name}.log", "ab")
    return subprocess.Popen(
        [JAVA, "-Xmx256m", "-Djdk.net.unixdomain.tmpdir=target", "-jar", "target/batchflow-0.1.0-SNAPSHOT.jar",
         f"--server.port={port}", "--management.server.port=-1", f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:5434/{DB}",
         f"--batchflow.workers={workers}", "--batchflow.lease=5s", "--batchflow.max-attempts=20",
         "--batchflow.retry-base=200ms", "--batchflow.fake-provider-latency=100ms",
         "--batchflow.fake-provider-failure-rate=0.05",
         "--spring.data.redis.database=1", f"--batchflow.token-limit={LIMIT}", f"--batchflow.token-window={WINDOW}s",
         "--batchflow.provider-timeout=2s", "--logging.level.dev.batchflow.provider=DEBUG"], cwd=ROOT, stdout=log, stderr=log,
        env={**os.environ, "BATCHFLOW_PASSWORD": PASSWORD})


def wait_for(condition, seconds, what):
    end = time.time() + seconds
    while time.time() < end:
        try:
            if condition():
                return
        except OSError:
            pass
        time.sleep(0.5)
    sys.exit(f"Timed out waiting for {what}; see {LOGS}")


def main():
    LOGS.mkdir(parents=True, exist_ok=True)
    for old in LOGS.glob("*.log"):
        old.unlink()
    subprocess.run(["docker", "compose", "up", "-d", "--wait"], cwd=ROOT, check=True, capture_output=True)
    sql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)", "batchflow")
    sql(f"CREATE DATABASE {DB}", "batchflow")
    subprocess.run(["docker", "compose", "exec", "-T", "redis", "redis-cli", "-n", "1", "FLUSHDB"], cwd=ROOT,
                   check=True, capture_output=True)
    random.seed(SEED)
    api, workers = start("api", 8081, 0), []
    try:
        wait_for(lambda: b"Started Batchflow" in (LOGS / "api.log").read_bytes(), 60, "the API")
        # Independent record of every save, so a job saved twice would be noticed.
        sql("""CREATE TABLE saves (job_id BIGINT);
               CREATE FUNCTION log_save() RETURNS trigger LANGUAGE plpgsql AS
                 'BEGIN INSERT INTO saves VALUES (NEW.id); RETURN NEW; END';
               CREATE TRIGGER log_save AFTER UPDATE OF result ON jobs FOR EACH ROW EXECUTE FUNCTION log_save()""")
        body = json.dumps({"prompts": [f"prompt {i}" for i in range(JOBS)]}).encode()
        request = urllib.request.Request("http://localhost:8081/batches", body, {"Content-Type": "application/json", **SIGN_IN})
        batch = json.load(urllib.request.urlopen(request, timeout=30))["id"]

        def progress():
            url = f"http://localhost:8081/batches/{batch}"
            return json.load(urllib.request.urlopen(urllib.request.Request(url, headers=SIGN_IN), timeout=10))["jobs"]

        began = time.time()
        workers = [start(f"worker{i}", 8082 + i, 4) for i in range(WORKERS)]
        wait_for(lambda: progress().get("DONE", 0) > 100, 60, "the first jobs")
        for kill in range(1, KILLS + 1):
            wait_for(lambda: any(b"charged tokens" in log_tail(i) for i in range(WORKERS)), 60, "a busy worker")
            busy = [i for i, w in enumerate(workers) if b"charged tokens" in log_tail(i)]
            victim = random.choice(busy)
            workers[victim].kill()  # like pulling the plug: no shutdown code runs
            workers[victim].wait()
            print(f"kill {kill}: worker{victim}, progress {progress()}", flush=True)
            (LOGS / f"worker{victim}.log").rename(LOGS / f"worker{victim}-killed{kill}.log")
            workers[victim] = start(f"worker{victim}", 8082 + victim, 4)
            time.sleep(3)
        wait_for(lambda: set(progress()) <= {"DONE", "DEAD"}, 120, "the batch to finish")
        print(f"finished in {time.time() - began:.0f} s")
    finally:
        for process in [api, *workers]:
            process.kill()
            process.wait()

    done, dead, wrong = map(int, sql("SELECT count(*) FILTER (WHERE status = 'DONE'), "
        "count(*) FILTER (WHERE status = 'DEAD'), count(*) FILTER (WHERE result IS DISTINCT FROM 'echo: ' || prompt) "
        "FROM jobs").split("|"))
    twice = int(sql("SELECT count(*) FROM (SELECT job_id FROM saves GROUP BY job_id HAVING count(*) > 1) t"))
    crashed = int(sql("SELECT count(*) FROM jobs WHERE last_error LIKE 'Worker stopped%'"))
    retried = int(sql("SELECT count(*) FROM jobs WHERE failures > 0"))
    print(f"jobs {JOBS} | done {done} | dead {dead} | wrong or missing result {wrong} | saved twice {twice}")
    print(f"jobs that failed at least once {retried}, last failure was a killed worker {crashed}")
    used = tokens_charged()
    busiest = busiest_window(used)
    rate = sum(t for _, t in used) / (used[-1][0] - used[0][0]) * WINDOW
    print(f"calls {len(used)} | tokens in the busiest {WINDOW} s: {busiest:,} of {LIMIT:,} allowed | average {rate:,.0f}")
    if busiest > LIMIT:
        sys.exit("FAILED: limit exceeded")
    if done != JOBS or wrong or twice or not crashed:
        sys.exit("FAILED")
    print("PASSED")


def tokens_charged():
    """(time, tokens) of every successful provider call, from the logs of all processes, including killed ones."""
    found = []
    for path in LOGS.glob("worker*.log"):
        for when, tokens in re.findall(r"^(\S+) .*charged tokens=(\d+)", path.read_text("utf-8", "replace"), re.M):
            found.append((datetime.datetime.fromisoformat(when).timestamp(), int(tokens)))
    return sorted(found)


def busiest_window(used):
    most = total = first = 0
    for when, tokens in used:
        total += tokens
        while when - used[first][0] >= WINDOW:
            total -= used[first][1]
            first += 1
        most = max(most, total)
    return most


def log_tail(i):
    path = LOGS / f"worker{i}.log"
    return path.read_bytes() if path.exists() else b""


if __name__ == "__main__":
    main()
