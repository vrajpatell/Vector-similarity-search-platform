# Deployment

Two supported shapes:

| | public demo (Vercel) | single-node server |
|---|---|---|
| purpose | let anyone try search, the benchmark lab and the HNSW explorer | hold your own data |
| data | 3 synthetic indexes (1,500 × 64), rebuilt on every cold start | persistent: WAL + snapshots on disk |
| writes | none (adapter allowlist + engine `read-only` mode) | API keys with roles and index patterns |
| limits | `demo` profile + adapter caps, per visitor | `default` profile, tunable |
| config | `vercel.json`, `api/index.mjs`, `deploy/` | `deploy/standalone/` |

## Public demo on Vercel

### How it works

- Vercel serves the console (`public/`) as static files and routes every other path to the Node
  function `api/index.mjs`.
- The function starts the bundled Java 21 runtime (`runtime/`, made with `jlink`) running
  `DemoMain` on a random loopback port, and reuses it while the instance stays warm.
- `DemoMain` builds the three indexes in memory, then serves them with read-only security and
  the `demo` limits. It trusts `X-Forwarded-For` only because nothing but the adapter can reach
  its port, so rate limits apply per visitor.
- The adapter forwards only an allowlist of routes:
  - reads: health probes, `_metrics`, `_stats`, `_cat/indices` and documents of the demo indexes
  - bounded searches
  - one benchmark at a time per instance
  - the explorer
- Everything else returns 404 from the adapter. Requests that reach the engine are still checked
  by it: it refuses writes and administration in read-only mode.

Limits that apply to the demo:

- Adapter: 16 KiB bodies, `size` ≤ 100, explorer graphs ≤ 2,000 points.
- Benchmarks: ≤ 5,000 × 64, ≤ 120 queries, ≤ 18 configurations, a 30 s budget.
- Engine (`Limits.demo()`): 6 expensive operations and 600 requests per minute per visitor,
  `num_candidates` ≤ 1,000, 8 concurrent searches.
- Across instances, each environment admits 6,000 routed requests and 60 expensive operations
  per 60-second window. A benchmark or graph build consumes one of each. Automatic graph rebuilds
  also consume an expensive slot. Health checks, static assets and internal polling are exempt.

### Configure the shared quota before deploying

Connect an Upstash Redis database to the Vercel project or set these **server-only** environment
variables for both Preview and Production. Use the same database for every instance of an
environment. Keep the token out of the repository, client bundle and logs.

- `UPSTASH_REDIS_REST_URL` holds the HTTPS REST endpoint.
- `UPSTASH_REDIS_REST_TOKEN` holds the write token with permission to run EVAL, INCR, PTTL and PEXPIRE.

The adapter uses one Redis key per bucket and environment. Each window starts on its first request.
All previews share the preview budget. Production has its own keys. Keep Vercel system variables
enabled so `VERCEL_ENV` identifies previews. No visitor data is sent to Redis. A full bucket returns
429 with the remaining wait in `Retry-After`. Missing credentials, timeouts or bad responses return
503 with a five-second retry hint. Static pages and health checks can still work during an outage.

The build smoke test stubs Redis. CI runs the Lua operation against disposable Redis and races
two workers for the last slot. The deployment check exercises real quota-backed reads and searches
before promotion. If it fails, check both Vercel variables and Redis availability, then redeploy.
The quota limits work admitted to Java. It cannot cap Vercel invocations or Redis requests.

### Build locally

```bash
bash deploy/build.sh
```

Needs Linux x86-64, Node 22+, curl and tar. The script:

1. Uses Java 21 if present, otherwise downloads Corretto 21 and verifies the vendor checksum. Does
   the same for Maven 3.9.9.
2. Runs `mvn -B -ntp verify`, so all tests must pass.
3. Builds the reduced runtime and compiles `DemoMain`.
4. Adapts the console copy (`deploy/console.mjs`), which fails if the console markup it edits has
   changed.
5. Runs `deploy/smoke.mjs` against the real adapter and JVM. It checks the probes and `_metrics`,
   the three indexes, self-match search, filtered and hybrid search, graph reproducibility, a
   refused write, a refused oversized request, and a benchmark.

`public/` and `runtime/` are generated and git-ignored.

### Deploy through CI (recommended)

`.github/workflows/deploy-demo.yml` runs only when started by hand (**Actions → Deploy demo →
Run workflow**).

Setup, done once:

- Repository secrets:
  - `VERCEL_TOKEN`
  - `VERCEL_ORG_ID`, `VERCEL_PROJECT_ID` (from `.vercel/project.json` after `vercel link`)
  - optionally `VERCEL_AUTOMATION_BYPASS_SECRET`, if Deployment Protection is on for previews
- Create GitHub environments `demo-preview` and `demo-production`, and add required reviewers to
  `demo-production`.
- Optionally set the repository variable `DEMO_PRODUCTION_URL` (for example
  `https://<project>.vercel.app`) to verify the public domain after promotion.

What the workflow does:

1. `vercel pull`, then `vercel build`. The build runs `deploy/build.sh`, so the tests and the smoke
   test gate the deployment.
2. `vercel deploy --prebuilt`. Production deployments use `--skip-domain`, so the new deployment is
   **not** yet public.
3. `node deploy/verify.mjs <deployment-url> <version>` checks the deployment:
   - `/_health` is green; `/_health/ready` and `/_health/live` answer
   - the version in `/_metrics` equals the POM version
   - all three indexes have 1,500 documents and self-match on search
   - writes are not routed
4. For production only, `vercel promote <deployment-url>` moves the domain to the verified
   deployment, then the public URL is verified again.

If any step fails, the workflow stops and the public domain keeps serving the previous deployment.

> Not exercised from this repository's development environment: the workflow needs Vercel
> credentials, which are deliberately not available there. `deploy/build.sh`, the smoke test and
> `deploy/verify.mjs` were run locally; the `vercel` CLI steps follow Vercel's documented
> prebuilt-deployment flow (CLI pinned to 69.6.1).

### Roll back

The demo holds no state, so a rollback is only a matter of which deployment serves the domain.

- **Fastest:** Vercel dashboard → the project → Deployments → a previous production deployment →
  **Promote** (or **Instant Rollback**).
- **CLI:**

  ```bash
  vercel rollback <previous-deployment-url> --token "$VERCEL_TOKEN"
  ```

  Without an argument, this rolls back to the previous production deployment.
- **Re-deploy a known-good commit:** run the workflow on that tag or commit. It builds, verifies
  and promotes as usual.

After a rollback, confirm with:

```bash
node deploy/verify.mjs https://<domain> <version>
```

Vercel stops auto-assigning the domain after a rollback until a deployment is promoted again.
That is the behaviour we want with a manual workflow.

### Manual deploy (no CI)

From a clean checkout, with the project linked (`vercel link`):

```bash
vercel deploy --prod
```

`vercel.json` runs the same build. Prefer the workflow: it verifies before the domain moves.

## Single-node server with persistent data

`deploy/standalone/` has two equivalent setups: a Compose file and a systemd unit.

- API-key security, with the keys file outside the image and repository.
- Data and backups on volumes.
- JSON logs with an access log.
- `--disk-min-free-mb 1024`.
- A readiness healthcheck.
- A 20 s drain on shutdown.

### Keys

```bash
java -cp target/vse.jar io.vse.server.security.ApiKeys ops admin '*'
```

This prints the key once, plus a JSON entry. Put the entry in a keys file,
`{"keys": [<entry>, ...]}`, and store the key in your secret manager. The file holds only SHA-256
digests, but treat it as sensitive and keep it out of git (`deploy/standalone/keys.json` is
ignored). Create one key per client, with the narrowest role and index patterns.

### Exercise the container

Run `bash deploy/docker-test.sh` from the repository root with Docker, curl and jq. The CI job builds
the image, starts a read-only instance on a loopback port, checks Docker health, UID 10001,
liveness and readiness, then repeats after a restart. It removes the test container and its volume.

### Docker Compose

```bash
docker compose -f deploy/standalone/compose.yml up -d --build
```

- The port is published on `127.0.0.1:9400` only. Put a TLS-terminating reverse proxy (nginx,
  Caddy, a cloud load balancer) in front, and send it `/_health/ready` for routing decisions.
- The keys file is mounted as a Compose secret and must be readable by uid 10001.
- `stop_grace_period: 40s` leaves time for the drain (20 s) and the flush.

### systemd

Copy `target/vse.jar` to `/opt/vse/` and create the `vse` user and the directories named in
`deploy/standalone/vse.service`. Then install the unit, run `systemctl daemon-reload` and
`systemctl enable --now vse`.

### Sizing

The JVM heap must hold, per index:

- **Vectors:** `n × dims × 4` bytes.
- **The graph or codes:** about `n × m × 2 × 4` bytes for HNSW; codes only for quantized IVF.
- **Metadata postings:** see the per-index `vse_index_metadata_bytes` metric.

Measured examples are in [BENCHMARKS.md](BENCHMARKS.md). For 100k × 128 HNSW it is about 90 MB
retained. Set `-Xms` equal to `-Xmx` and leave headroom: the heap circuit breaker pauses writes
when the heap is still 92% full after GC (85% in the `demo` profile).

### Operating it

- **Backups and restore:** [OPERATIONS.md](OPERATIONS.md#backups).
- **Durability:** `request` durability (the default) fsyncs before acknowledging. See
  [OPERATIONS.md](OPERATIONS.md#what-an-acknowledged-write-means).
- **Monitoring:** scrape `/_metrics` with a reader key.

  | alert | condition |
  |---|---|
  | node not ready | `vse_ready == 0` |
  | disk filling | `vse_disk_writes_blocked == 1`, or `vse_disk_free_bytes` trending down |
  | snapshots failing | `increase(vse_snapshot_failures_total[1h]) > 0` |
  | WAL growing | `vse_wal_size_bytes` growing without snapshots |
  | heap pressure | `vse_jvm_heap_used_bytes / vse_jvm_heap_max_bytes > 0.85` sustained |
  | rejected requests | a rising `vse_http_rejections_total` |
  | latency | p99 from `vse_http_request_duration_seconds` |

- **Upgrades:** stop the server (it drains and flushes), replace the jar or image, start. 0.2
  reads 0.1 data directories unchanged. Take a backup first.

This is a single node: no replication or failover. For availability, run a warm standby restored
from backups, or wait for replication (see [DESIGN.md](DESIGN.md)).
