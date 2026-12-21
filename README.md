# vse: Vector Similarity Search Engine

A vector + hybrid search engine written in core Java 21. It has concurrent **HNSW**, **IVF** with
**int8 / product quantization**, **filter-aware ANN** with an adaptive query planner (including
ACORN-style two-hop traversal), **BM25** + **RRF** hybrid ranking, a **write-ahead log with group
commit**, crash-safe snapshots, and an **Elasticsearch-compatible REST API**. Its only runtime
dependency is Jackson.

```
50k x 128, m=16, ef_construction=100, num_candidates=100, both engines over HTTP, same client
(docs/BENCHMARKS.md; one 4-core machine, single client, unfiltered kNN)
                        recall@10   p50 ms   p99 ms
  elasticsearch 8.17    0.999       3.20     7.61
  vse 0.2.0-SNAPSHOT    0.997       1.23     4.31
```

## Highlights

| Area | What's here |
|---|---|
| **ANN algorithms** | HNSW with the diversity heuristic; IVF with parallel k-means++; exact (flat) search with parallel scan |
| **Concurrency** | HNSW inserts run in parallel, with a per-adjacency-list monitor and never two locks held, so deadlock is impossible by construction. Indexing and search share a read lock; lock-free bitsets; one virtual thread per HTTP request |
| **Quantization** | int8 scalar (asymmetric scoring) and product quantization (ADC lookup tables), both on **residuals**, with exact rescoring of an oversampled shortlist |
| **Filtered ANN** | `filtered_traversal` (Lucene-style), `two_hop` (ACORN-1), `exact`, and a cost-based `auto` planner (scan when the matches are cheaper to scan than to traverse), with a visit budget that caps worst-case latency |
| **Hybrid search** | BM25 inverted index plus reciprocal rank fusion or linear fusion, under the same filter |
| **Storage** | Binary WAL (CRC32C framing, group-commit fsync, `request`/`async` durability, per-write sequence numbers so concurrent writes recover exactly as readers saw them, torn tails truncated but mid-log corruption refused), atomic snapshots, parallel recovery, force merge to expunge deletes |
| **API** | `PUT /{index}`, `_doc`, `_bulk` (NDJSON), `_search` with `knn` / `query.match` / `filter` / `rank.rrf`, `_flush`, `_forcemerge`, `_stats`, backups, ES-shaped errors, `profile: true` ([reference](docs/API.md)) |
| **Security & limits** | API keys with roles and index patterns, read-only mode, refusal to listen on a network unauthenticated; per-process limits with backpressure (429 + `Retry-After`), a heap circuit breaker and a disk watermark |
| **Operations** | Prometheus `/_metrics`, liveness/readiness probes, request ids, JSON logs, draining shutdown, verified backups and isolated restore, damaged indices isolated instead of discarded |
| **Web console** | Built-in UI at `/_ui/`: a search playground, a benchmark lab that runs recall/QPS/memory sweeps on the server and charts them live, and an HNSW explorer that animates a real traversal on a 2-D graph |
| **Evidence** | Tests (recall floors, concurrency, SIGKILL crash recovery, a brute-force filter reference, authorization route by route, limits, HTTP end to end), a CI-gated benchmark report, and an equal-path comparison with real Elasticsearch |

## Quick start

```bash
mvn -q package            # builds target/vse.jar and runs the tests
```

```bash
java -jar target/vse.jar --port 9400 --data ./data   # binds 127.0.0.1, no auth needed locally
```

Then open **http://localhost:9400/** in a browser (it redirects to the web console at `/_ui/`).

```bash
./scripts/demo.sh         # guided tour against a running server
```

Or with Docker (vse plus Elasticsearch for comparison):

```bash
docker compose up -d
```

### Example

```bash
curl -XPUT localhost:9400/products -H 'Content-Type: application/json' -d '{
  "dims": 384, "similarity": "cosine",
  "index": {"type": "hnsw", "m": 16, "ef_construction": 100}
}'

curl -XPOST localhost:9400/products/_bulk -H 'Content-Type: application/x-ndjson' --data-binary @products.ndjson

curl -XPOST localhost:9400/products/_search -H 'Content-Type: application/json' -d '{
  "knn":   {"query_vector": [...], "k": 10, "num_candidates": 100,
            "filter": {"bool": {"must": [{"term": {"category": "shoes"}},
                                         {"range": {"price": {"lt": 150}}}]}}},
  "query": {"match": {"text": "waterproof trail"}},
  "rank":  {"rrf": {"rank_constant": 60}},
  "size": 10,
  "profile": true
}'
```

`profile` reports the execution strategy the planner chose (e.g. `hnsw(two_hop)`,
`exact(filter=412)`, `ivf(nprobe=16,int8,rescore=30)`), how many vectors were scored, and the
filter cardinality.

### Security

The server binds to `127.0.0.1` and needs no credentials there. To serve a network, give it API
keys (reader, writer and admin roles, scoped by index patterns) or run it read-only:

```bash
java -cp target/vse.jar io.vse.server.security.ApiKeys ops admin '*'   # prints a key + file entry
java -jar target/vse.jar --host 0.0.0.0 --api-keys-file keys.json
curl -H "Authorization: Bearer $VSE_KEY" localhost:9400/_cat/indices
```

On any non-loopback address the server refuses to start without one of these choices. See
[docs/SECURITY.md](docs/SECURITY.md).

### Operations

```bash
java -jar target/vse.jar --log-format json --access-log true --backup-dir ./backups
curl localhost:9400/_health/ready          # 503 while draining or an index is unavailable
curl localhost:9400/_metrics               # Prometheus text
curl -XPUT localhost:9400/_backup/nightly  # verified, checksummed copy of every index
```

See [docs/OPERATIONS.md](docs/OPERATIONS.md) and, for the Vercel demo and a single-node
production setup (Compose or systemd), [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md).

### Index types

```jsonc
{"index": {"type": "flat"}}                                    // exact
{"index": {"type": "hnsw", "m": 16, "ef_construction": 100,
           "exact_selectivity": 0.01, "two_hop_selectivity": 0.3, "exact_cost_ratio": 4}}
{"index": {"type": "ivf", "nlist": 1024, "nprobe": 16,
           "quantization": "none" | "int8" | "pq", "pq_m": 48, "oversample": 4}}
```

Documents are JSON objects. `vector` and `text` are reserved; every other top-level scalar (or array
of scalars) is a filterable field (`term`, `terms`, `range`, `exists`, `bool`).

## Web console

The server ships a dependency-free web UI (plain HTML, CSS and JavaScript under
`src/main/resources/ui/`, served from the jar) so the engine can be explored without writing a
request by hand:

| Tab | What it does |
|---|---|
| **Overview** | Live index stats, and a one-click loader for a synthetic product catalogue (`POST /_demo/products`) whose vectors, titles and fields agree, so kNN, BM25 and hybrid fusion all have real structure |
| **Search playground** | Build a query from a document ("more like this"), a random vector and/or text; add `term` / `range` / `exists` filters; pick `k`, `num_candidates`, filter strategy, `nprobe` and RRF or linear fusion. Results show the `profile` (strategy executed, vectors scored, filter matches). **Compare filter strategies** runs the same query under each forced strategy and reports cost and recall against exact. Copy any request as `curl` |
| **Benchmark lab** | Configure a run (data size, dimensions, spread, HNSW `m` / `ef_construction`, `ef` and `nprobe` sweeps, quantizations, filter selectivities and strategies) or pick a preset. It runs on the server as a background job (`POST /_bench`) and streams rows into a recall-vs-QPS chart, filtered-search cost and recall charts, an estimated-working-set chart and a table (copy as Markdown or download JSON) |
| **HNSW explorer** | Builds a 2-D HNSW graph (`POST /_viz/hnsw/build`) and draws its layers. Click anywhere to search: the traversal is animated from the server's trace (`POST /_viz/hnsw/search`), with HNSW hits and the exact nearest neighbours overlaid. The filter slider shows filtered traversal, two-hop and the planner's fallback to exact |

Supporting endpoints: `GET /_bench/_defaults` (default spec plus server limits), `GET /_bench`
(recent jobs), `GET /_bench/{id}` (status, progress and rows), `DELETE /_bench/{id}` (cancel).
One benchmark runs at a time (a second returns `409`), and specs are capped at 200k vectors,
1,024 dims and 40M values so a single request cannot exhaust the server.

## Benchmarks

Full tables, methods and caveats are in [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md). The CI-gated
report:

```bash
java -Xmx3g -cp target/vse.jar io.vse.bench.ReportBench --configs 5000x64,20000x64,100000x128 \
    --queries 300 --k 10 --threads 4 --seed 42 --suite core --out bench-report.json
java -cp target/vse.jar io.vse.bench.ReportValidator bench-report.json bench/thresholds.json
```

The sweep harness on real data, and the equal-path Elasticsearch comparison:

```bash
java -cp target/vse.jar io.vse.bench.Benchmark --base sift_base.fvecs --query sift_query.fvecs --similarity l2_norm
```

```bash
java -cp target/vse.jar io.vse.es.EsCompare --es http://localhost:9200 --vse http://localhost:9400 --clients 1,4,8 --queries 300
```

Selected v0.2 results:
- 100k × 128, gaussian mixture, 300 queries, k = 10, 4 search threads, one 4-core container.
- Filters are range queries on a metadata attribute.
- From [`docs/results/bench-report-v0.2.0-dev-core.json`](docs/results/bench-report-v0.2.0-dev-core.json).

| | R@10 | R@100 | QPS | p99 ms | vectors scored / query |
|---|---:|---:|---:|---:|---:|
| exact | 1.000 | 1.000 | 866 | 10.46 | 100,000 |
| HNSW ef=100 | 0.996 | 0.970 | 12,855 | 0.48 | 1,055 |
| IVF int8 nprobe=8 (13 MB working set vs HNSW's 72 MB) | 0.997 | 0.980 | 11,925 | 0.48 | 1,622 |
| filter 20%: auto → two-hop | 0.995 | 0.886 | 3,413 | 1.81 | 3,036 |
| filter 5%: auto → exact | 1.000 | 1.000 | 5,099 | 0.93 | 4,966 |
| filter 0.5%: auto → exact (filtered traversal: 116 QPS) | 1.000 | 1.000 | 119,006 | 0.05 | 499 |

The planner validation matrix also records where `auto` falls short: tightly clustered data at
mid selectivity, and structureless data at 20–50%. See
[BENCHMARKS.md](docs/BENCHMARKS.md#planner-validation-v02).

## Project layout

```
src/main/java/io/vse/
  core/          VectorUtil (unrolled kernels), similarities, VectorIndex SPI
  index/         FlatIndex, ExactSearch, hnsw/HnswIndex, ivf/IvfIndex
  quantization/  KMeans, ScalarQuantizer, ProductQuantizer
  text/          Analyzer, Bm25Index
  search/        Filter DSL, HybridFusion (RRF, linear), request/response
  engine/        SearchIndex (per-index concurrency, filters, recovery), SearchEngine
  storage/       DocumentCodec, WriteAheadLog, SnapshotStore
  server/        HttpApi, RequestParser, Main, BenchmarkJobs, HnswExplorer, DemoData
  server/security/  API keys, roles, permissions
  es/            ElasticsearchClient, EsCompare
  bench/         BenchmarkSpec, BenchmarkRunner, Benchmark (CLI), Datasets (synthetic, .fvecs),
                 ReportBench / ReportValidator / ReportTables (CI-gated report)
src/main/resources/ui/  web console (index.html, app.js, charts.js, styles.css)
bench/           recall thresholds for the CI gate
api/, deploy/    Vercel demo adapter, build, smoke test and post-deploy verification;
                 deploy/standalone/ (Compose, systemd)
docs/            DESIGN, API, OPERATIONS, SECURITY, DEPLOYMENT, BENCHMARKS, results/ (raw JSON)
```

## Documentation

- [Design document](docs/DESIGN.md): architecture, the concurrency model, the filter planner,
  durability guarantees, alternatives considered, and the path to sharding and replication.
- [API reference](docs/API.md): routes, permissions, search DSL, status codes, metrics.
- [Operations](docs/OPERATIONS.md): durability guarantees, recovery behaviour, backup and
  restore, resource limits, observability, shutdown.
- [Deployment](docs/DEPLOYMENT.md): the Vercel demo (build, CI deploy, verification, rollback)
  and a single-node persistent server.
- [Benchmarks](docs/BENCHMARKS.md): every published number, with the command and data behind it.
- [Changelog](CHANGELOG.md).
- [Security](docs/SECURITY.md): API keys, roles, index patterns, read-only mode and the demo
  loader's replacement safety.
- [Contributing](CONTRIBUTING.md): async review etiquette, PR evidence expectations, and the
  AI-assisted development policy.

## Requirements

JDK 21+ and Maven 3.9+. Docker is optional (for the Elasticsearch comparison).
