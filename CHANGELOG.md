# Changelog

All notable changes to this project. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
[Semantic Versioning](https://semver.org/). Before 1.0, a minor version may change behaviour;
such changes are listed under **Changed** with the reason.

## [0.2.0] (unreleased; the build reports `0.2.0-SNAPSHOT`)

Hardening release: metadata memory, authentication, storage reliability, resource limits,
benchmark gates, a Vercel demo and observability. Indexes, snapshots and WAL files written by 0.1
open unchanged; there is no format change.

### Added

- **Authentication and authorization.** API keys (Bearer tokens stored as SHA-256 digests), roles
  `reader` / `writer` / `admin`, index-pattern scoping, and modes `open`, `api-key` and
  `read-only`. A server bound to a non-loopback address refuses to start without an explicit
  security choice. See [docs/SECURITY.md](docs/SECURITY.md).
- **Backups.** `PUT /_backup/{name}`, `GET /_backup[/{name}]` (verify), and
  `POST /_backup/{name}/_restore` restore into a new index through staging. Manifests carry
  SHA-256 checksums. The offline tool is `io.vse.engine.BackupTool`.
- **Resource limits** (`--limits default|demo`): body size, bulk size, concurrent searches and
  writes with bounded queues (429 + `Retry-After`), result window and `num_candidates` caps,
  index construction caps, per-client token buckets, an after-GC heap circuit breaker, benchmark
  timeouts and a single force-merge slot.
- **Observability.** `X-Request-Id` on every response and in log lines, `--log-format json`, an
  opt-in access log, Prometheus metrics at `GET /_metrics` (requests, latency histograms,
  rejections, JVM heap and GC, disk, per-index documents, memory, WAL and snapshots), the
  `/_health/live` and `/_health/ready` probes, and a draining shutdown (`--shutdown-grace-s`).
- **Benchmark report and gate.** `io.vse.bench.ReportBench` writes JSON with recall@1/10/100,
  QPS, p50/p95/p99, vectors scored, build time, working set, heap and GC share.
  `ReportValidator` fails CI on missing configurations, invalid metrics or recall below
  [bench/thresholds.json](bench/thresholds.json). `ReportTables` renders the tables. A planner
  validation suite compares `auto` with every forced strategy and the pre-0.2 planner.
- **Equal-path Elasticsearch comparison.** `EsCompare --vse URL` sends identical HTTP requests to
  both engines.
- **Vercel demo.** A read-only, bounded deployment of the same engine (`api/`, `deploy/`,
  `vercel.json`), a manual deploy workflow that verifies before promoting, and
  [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md).
- **Standalone deployment configuration**: `deploy/standalone/compose.yml` and `vse.service`.
- `HnswIndex` accepts a seeded level source for reproducible graphs.
- `GET /_stats` reports `node.memory`, `node.disk`, `node.unavailable_indices` and per-index
  `metadata` and `snapshot` sections.

### Changed

- **Metadata postings** are adaptive (a single ordinal, a sorted array, or a bit set) with a
  sorted numeric index for ranges. Heap for 100k documents with unique keyword values fell from
  2,389 MB to 7.1 MB, and narrow range filters run 56x–140x faster
  ([BENCHMARKS](docs/BENCHMARKS.md#metadata-memory-adaptive-postings-v02)).
- **Filter planner**: `auto` also scans exactly when the filter matches at most
  `exact_cost_ratio × ef × m` documents (default ratio 4). `exact_cost_ratio: 0` restores the 0.1
  planner.
- **Demo loading** builds a staging index and promotes it; replacing an existing index requires
  `replace: true` (409 otherwise).
- **Unopenable indices** are isolated (503 `index_unavailable_exception`) with their files
  untouched, instead of stopping startup. A `node.lock` file prevents two processes from sharing a
  data directory.
- **Disk watermark**: index and bulk writes return 507 below `--disk-min-free-mb` (default 512);
  deletes continue.
- **500 responses** contain the request id instead of the exception text.
- The default bind address is `127.0.0.1`.
- Console labels call `hot_bytes` an estimated working set, not resident memory.

### Fixed

- **~40 ms added to every keep-alive HTTP request**: the JDK HTTP server left Nagle's algorithm on
  (search p50 measured 44 ms over HTTP against 0.08 ms in process). TCP_NODELAY is now on.
- Metadata numbers that are NaN or infinite are rejected. They used to come back as strings after
  a restart.
- `_bulk` actions whose `_index` names another index are rejected. They used to be written to the
  path's index.
- Snapshot and WAL decoding is bounded, so a corrupt length cannot allocate gigabytes. An
  interrupted `snapshot.bin.tmp` is removed on recovery.
- Explorer searches no longer count as expensive operations. Under the demo profile they were
  throttled after six clicks a minute.
- The CI benchmark job had no recall assertion; it now gates on recall.

### Security

- Credentials never appear in logs, URLs or error messages; tests assert it for denials and the
  access log.
- Authorization happens before index lookup, so a caller cannot probe for index names it may not
  read; `_cat`, `_stats` and `_metrics` list only visible indices.

## [0.1.0]

First version: HNSW, IVF (int8 / PQ), exact search, filtered ANN with `auto` / `exact` /
`filtered_traversal` / `two_hop`, BM25 with RRF and linear fusion, a WAL with group commit,
snapshots, an Elasticsearch-shaped REST API, a web console with a benchmark lab and HNSW explorer,
and an Elasticsearch comparison tool.
