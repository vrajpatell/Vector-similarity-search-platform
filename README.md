# vse: Vector Similarity Search Engine

A vector + hybrid search engine written in core Java 21. It has concurrent **HNSW**, **IVF** with
**int8 / product quantization**, **filter-aware ANN** with an adaptive query planner (including
ACORN-style two-hop traversal), **BM25** + **RRF** hybrid ranking, a **write-ahead log with group
commit**, crash-safe snapshots, and an **Elasticsearch-compatible REST API**. Its only runtime
dependency is Jackson.

```
recall@10 vs Elasticsearch 8.17 (same data, m=16, ef_construction=100, num_candidates=100)
  elasticsearch hnsw       0.999
  elasticsearch int8_hnsw  0.911
  vse hnsw                 0.997
  vse ivf int8 (residual + rescore)  0.998  at 3.7x less resident memory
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
| **API** | `PUT /{index}`, `_doc`, `_bulk` (NDJSON), `_search` with `knn` / `query.match` / `filter` / `rank.rrf`, `_flush`, `_forcemerge`, `_stats`, ES-shaped errors, `profile: true` |
| **Web console** | Built-in UI at `/_ui/`: a search playground, a benchmark lab that runs recall/QPS/memory sweeps on the server and charts them live, and an HNSW explorer that animates a real traversal on a 2-D graph |
| **Evidence** | 73 tests (recall floors, concurrency, crash recovery, HTTP end to end), a benchmark harness, and a side-by-side comparison with real Elasticsearch |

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

### Index types

```jsonc
{"index": {"type": "flat"}}                                    // exact
{"index": {"type": "hnsw", "m": 16, "ef_construction": 100,
           "exact_selectivity": 0.01, "two_hop_selectivity": 0.3}}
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
| **Benchmark lab** | Configure a run (data size, dimensions, spread, HNSW `m` / `ef_construction`, `ef` and `nprobe` sweeps, quantizations, filter selectivities and strategies) or pick a preset. It runs on the server as a background job (`POST /_bench`) and streams rows into a recall-vs-QPS chart, filtered-search cost and recall charts, a resident-memory chart and a table (copy as Markdown or download JSON) |
| **HNSW explorer** | Builds a 2-D HNSW graph (`POST /_viz/hnsw/build`) and draws its layers. Click anywhere to search: the traversal is animated from the server's trace (`POST /_viz/hnsw/search`), with HNSW hits and the exact nearest neighbours overlaid. The filter slider shows filtered traversal, two-hop and the planner's fallback to exact |

Supporting endpoints: `GET /_bench/_defaults` (default spec plus server limits), `GET /_bench`
(recent jobs), `GET /_bench/{id}` (status, progress and rows), `DELETE /_bench/{id}` (cancel).
One benchmark runs at a time (a second returns `409`), and specs are capped at 200k vectors,
1,024 dims and 40M values so a single request cannot exhaust the server.

## Benchmarks

Full tables are in [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md). Run them yourself:

```bash
java -cp target/vse.jar io.vse.bench.Benchmark --n 100000 --dims 128 --suite all
```

```bash
java -cp target/vse.jar io.vse.bench.Benchmark --base sift_base.fvecs --query sift_query.fvecs --similarity l2_norm
```

```bash
java -cp target/vse.jar io.vse.es.EsCompare --es http://localhost:9200 --index-type int8_hnsw
```

Selected results (100k × 128, 4 cores):

| | recall@10 | QPS | vectors scored / query |
|---|---:|---:|---:|
| exact | 1.000 | 748 | 100,000 |
| HNSW ef=50 | 0.983 | 16,006 | 791 |
| IVF nprobe=8 | 0.997 | 8,304 | 1,534 |
| IVF-PQ m=32, rescored | 0.986 | 16,354 | 3,366 (12x less memory) |
| filter 5%: filtered traversal | 0.995 | 614 | 21,493 |
| filter 5%: **two-hop (ACORN-1)** | 0.980 | 3,811 | **1,408** |
| filter 0.5%: **auto → exact** | **1.000** | **67,109** | 483 |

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
src/main/resources/ui/  web console (index.html, app.js, charts.js, styles.css)
  es/            ElasticsearchClient, EsCompare
  bench/         BenchmarkSpec, BenchmarkRunner, Benchmark (CLI), Datasets (synthetic, .fvecs)
docs/            DESIGN.md (architecture & trade-offs), BENCHMARKS.md
```

## Documentation

- [Design document](docs/DESIGN.md): architecture, the concurrency model, the filter planner,
  durability guarantees, alternatives considered, and the path to sharding and replication.
- [Operations](docs/OPERATIONS.md): durability guarantees, recovery behaviour, backup and
  restore.
- [Security](docs/SECURITY.md): API keys, roles, index patterns, read-only mode and the demo
  loader's replacement safety.
- [Contributing](CONTRIBUTING.md): async review etiquette, PR evidence expectations, and the
  AI-assisted development policy.

## Requirements

JDK 21+ and Maven 3.9+. Docker is optional (for the Elasticsearch comparison).
